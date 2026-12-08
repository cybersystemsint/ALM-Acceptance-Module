package com.zain.almksazain.services;

import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import com.zain.almksazain.controller.AgingReportController;
import com.zain.almksazain.model.DCC;
import com.zain.almksazain.model.DCCLineItem;
import com.zain.almksazain.model.User;
import com.zain.almksazain.model.departmentsdata;
import com.zain.almksazain.model.tbCategoryApprovalRequests;
import com.zain.almksazain.model.tbCategoryApprovals;
import com.zain.almksazain.model.tbPurchaseOrder;
import com.zain.almksazain.model.tb_PurchaseOrderUPL;
import com.zain.almksazain.repo.DCCRepository;
import com.zain.almksazain.repo.DccLineRepo;
import com.zain.almksazain.repo.TbCategoryApprovalRequestsRepository;
import com.zain.almksazain.repo.TbCategoryApprovalsRepository;
import com.zain.almksazain.repo.UserRepository;
import com.zain.almksazain.repo.deptsrepo;
import com.zain.almksazain.repo.tbPurchaseOrderRepo;
import com.zain.almksazain.repo.tbPurchaseOrderUPLRepo;
import com.zain.almksazain.specs.AgingReportDccSpecifications;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
@Service
public class DccPoCombinedService {
   private static final Logger logger = LogManager.getLogger(DccPoCombinedService.class);


    private static final String DATE_FORMAT = "d-MMM-yyyy";

    @Autowired private DCCRepository dccRepository;
    @Autowired private DccLineRepo dccLineRepo;
    @Autowired private tbPurchaseOrderRepo purchaseOrderRepository;
    @Autowired private tbPurchaseOrderUPLRepo tbPurchaseOrderUPLRepo;
    @Autowired private TbCategoryApprovalRequestsRepository tbCategoryApprovalRequestsRepo;
    @Autowired private TbCategoryApprovalsRepository tbCategoryApprovalsRepo;
    @Autowired private UserRepository userAccountRepo;
    @Autowired private deptsrepo tbDepartmentRepo;

    // A filtered aging request has to build every candidate row before it can
    // filter (see loadAndFilterAgingRows). Built rows are cached briefly per
    // supplier/status so a user refining a filter reuses one load, concurrent
    // identical requests share a single in-flight load, and only a few loads
    // may run at once - unbounded parallel loads were saturating the JVM's CPU.
    @Value("${aging.report.cache-ttl-seconds:60}")
    private long agingRowsCacheTtlSeconds;

    @Value("${aging.report.max-concurrent-loads:2}")
    private int maxConcurrentAgingLoads;

    // How long a request waits for a free load slot before giving up: short for
    // interactive grid requests, long for background export jobs.
    private static final long GRID_LOAD_WAIT_SECONDS = 30;
    private static final long EXPORT_LOAD_WAIT_SECONDS = 300;
    // Longest a full load is expected to take (the Full Aging Report, ~10k requests, takes ~20s).
    // Requests waiting on another request's load give up after their permit wait plus this.
    private static final long MAX_LOAD_SECONDS = 300;

    private Semaphore agingLoadPermits;
    private final ConcurrentHashMap<String, CachedAgingRows> agingRowsCache = new ConcurrentHashMap<>();

    private static final class CachedAgingRows {
        final CompletableFuture<List<Map<String, Object>>> rows = new CompletableFuture<>();
        final long createdAtMillis = System.currentTimeMillis();
        volatile long loadedAtMillis;

        boolean isExpired(long nowMillis, long ttlMillis) {
            if (!rows.isDone()) {
                // A load still unfinished after MAX_LOAD_SECONDS has hung or died without completing
                // the entry: drop it so later requests start a fresh load instead of waiting on it.
                return nowMillis - createdAtMillis > TimeUnit.SECONDS.toMillis(MAX_LOAD_SECONDS);
            }
            return !rows.isCompletedExceptionally() && nowMillis - loadedAtMillis > ttlMillis;
        }
    }

    @PostConstruct
    void initAgingLoadPermits() {
        agingLoadPermits = new Semaphore(Math.max(1, maxConcurrentAgingLoads));
    }

   private static final Map<String, ColumnInfo> COLUMN_MAPPINGS = new HashMap<>();
    private static final List<String> CALCULATED_COLUMNS = Arrays.asList(
            "uplacptRequestValue", "userAging", "totalAging", "userAgingInDays",
            "totalAgingInDays", "requestAmountSAR", "approvalCount", "approverComment", "pendingApprovers"
    );

    static {
        // DCC Columns - FIXED: Use actual keys from buildGroupedRow(), not database field names
        COLUMN_MAPPINGS.put("recordNo", new ColumnInfo("recordNo", "numeric", EntityType.DCC));
        COLUMN_MAPPINGS.put("vendorComment", new ColumnInfo("vendorComment", "string", EntityType.DCC));
        COLUMN_MAPPINGS.put("vendorName", new ColumnInfo("vendorName", "string", EntityType.DCC));
        COLUMN_MAPPINGS.put("vendorEmail", new ColumnInfo("vendorEmail", "string", EntityType.DCC));
        COLUMN_MAPPINGS.put("dccId", new ColumnInfo("dccId", "string", EntityType.DCC));
        COLUMN_MAPPINGS.put("dccCreatedDate", new ColumnInfo("dccCreatedDate", "date", EntityType.DCC)); // FIXED
        COLUMN_MAPPINGS.put("poNumber", new ColumnInfo("poNumber", "string", EntityType.DCC));
        COLUMN_MAPPINGS.put("dccAcceptanceType", new ColumnInfo("dccAcceptanceType", "string", EntityType.DCC)); // FIXED
        COLUMN_MAPPINGS.put("dccStatus", new ColumnInfo("dccStatus", "string", EntityType.DCC)); // FIXED
        COLUMN_MAPPINGS.put("isReceived", new ColumnInfo("isReceived", "string", EntityType.DCC));
        COLUMN_MAPPINGS.put("createdBy", new ColumnInfo("createdBy", "string", EntityType.DCC));
        COLUMN_MAPPINGS.put("createdByName", new ColumnInfo("createdByName", "string", EntityType.DCC)); // FIXED

        // PO Columns
        COLUMN_MAPPINGS.put("projectName", new ColumnInfo("projectName", "string", EntityType.PURCHASE_ORDER));
        COLUMN_MAPPINGS.put("newProjectName", new ColumnInfo("newProjectName", "string", EntityType.PURCHASE_ORDER));
        COLUMN_MAPPINGS.put("supplierId", new ColumnInfo("supplierId", "string", EntityType.PURCHASE_ORDER));
        COLUMN_MAPPINGS.put("poId", new ColumnInfo("poId", "string", EntityType.PURCHASE_ORDER));

        // Line Item Columns - FIXED: Use actual keys from buildGroupedRow()
        COLUMN_MAPPINGS.put("lnLocationName", new ColumnInfo("lnLocationName", "string", EntityType.LINE_ITEM));
        COLUMN_MAPPINGS.put("lnScopeOfWork", new ColumnInfo("lnScopeOfWork", "string", EntityType.LINE_ITEM));
        COLUMN_MAPPINGS.put("lnInserviceDate", new ColumnInfo("lnInserviceDate", "date", EntityType.LINE_ITEM)); // FIXED

        // Approval Request Columns - FIXED
        COLUMN_MAPPINGS.put("dateApproved", new ColumnInfo("dateApproved", "date", EntityType.APPROVAL_REQUEST)); // FIXED

        // Calculated numeric columns
        COLUMN_MAPPINGS.put("requestAmountSAR", new ColumnInfo("requestAmountSAR", "numeric", EntityType.DCC));
    }

    public Map<String, Object> getAgingReport(
            String supplierId, String columnName, String searchQuery, int page, int size) {

            logger.debug("Fetching aging report for supplierId={} page={} size={}", supplierId, page, size);
            page = Math.max(page, 1);
            size = Math.max(size, 1);

            final String onlyStatus = "inprocess";
            Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "recordNo"));

            // Fast! Only get single page from DB, filtering by supplier in DB if set
            Page<DCC> dccPage = (supplierId != null && !"0".equals(supplierId.trim()))
                ? dccRepository.findAllBySupplierVendorAndStatus(supplierId, onlyStatus, pageable)
                : dccRepository.findAllByStatus(onlyStatus, pageable);

            List<DCC> dccList = dccPage.getContent();

            if (dccList.isEmpty()) {
                    logger.info("No DCC records found for supplierId={} page={} size={}", supplierId, page, size);
                return buildResponseFromList(Collections.emptyList(), page, size, 0, 0);
            }

            // Efficient batch preload for only records on this page
            Map<String, Object> preloaded = preloadRelatedData(dccList);

            @SuppressWarnings("unchecked")
            Map<String, tbPurchaseOrder> poMap = (Map<String, tbPurchaseOrder>) preloaded.get("poMapByPoNumber");
            @SuppressWarnings("unchecked")
            Map<String, List<DCCLineItem>> lineItemsMap = (Map<String, List<DCCLineItem>>) preloaded.get("lineItemsMap");
            @SuppressWarnings("unchecked")
            Map<Integer, tbCategoryApprovalRequests> approvalRequestMap = (Map<Integer, tbCategoryApprovalRequests>) preloaded.get("approvalRequestMap");
            @SuppressWarnings("unchecked")
            Map<Integer, List<tbCategoryApprovals>> approvalsMap = (Map<Integer, List<tbCategoryApprovals>>) preloaded.get("approvalsMap");
            @SuppressWarnings("unchecked")
            Map<String, User> userMap = (Map<String, User>) preloaded.get("userMap");
            @SuppressWarnings("unchecked")
            Map<String, List<tb_PurchaseOrderUPL>> uplMap = (Map<String, List<tb_PurchaseOrderUPL>>) preloaded.get("uplMap");
            @SuppressWarnings("unchecked")
            Map<String, tbPurchaseOrder> poByNumberLine = (Map<String, tbPurchaseOrder>) preloaded.get("poByNumberLine");
            @SuppressWarnings("unchecked")
            Map<Long, departmentsdata> depMap = (Map<Long, departmentsdata>) preloaded.get("departmentsMap");

            List<Map<String, Object>> groupedResults = dccList.stream()
                .map(dcc -> buildGroupedRow(
                    dcc, poMap, lineItemsMap, approvalRequestMap, approvalsMap, userMap,
                    uplMap, poByNumberLine, depMap))
                .collect(Collectors.toList());

            // This method is only ever called with no filter (see AgingReportController -
            // any non-empty filter routes to getAgingReportWithMultipleFilters instead,
            // which correctly loads all matching rows before filtering/paginating). A
            // single-column filter-then-paginate branch used to live here too, but it
            // filtered *after* already slicing one DB page, giving wrong totals - removed
            // rather than left as a landmine for a future caller.
            return buildResponse(dccPage, groupedResults, page, size);
    }
  
    // Helper methods for filtering
    private boolean isExactMatchColumn(String columnName) {
        if (columnName == null) return false;
        String lowerColumn = columnName.toLowerCase().trim();
        return Arrays.asList("dccid", "dccstatus", "dccacceptancetype", "isreceived").contains(lowerColumn);
    }

    private boolean isNumericColumn(String columnName) {
        if (columnName == null) return false;
        String lowerColumn = columnName.toLowerCase().trim();
        return Arrays.asList(
                "recordno", "approvalcount", "useragingindays", 
                "totalagingindays", "requestamountsar"
        ).contains(lowerColumn);
    }

    private boolean isDateColumn(String columnName, ColumnInfo mapping) {
        if (columnName == null) return false;
        String lowerColumn = columnName.toLowerCase().trim();
        return Arrays.asList("dcccreateddate", "dateapproved", "lninservicedate").contains(lowerColumn) ||
                (mapping != null && "date".equalsIgnoreCase(mapping.getType()));
    }

    private String formatValueForDateComparison(Object value) {
        if (value == null) return null;
        String strValue = value.toString().trim();
        
        // Since dates are already formatted strings like "13-Oct-2025", return as-is
        if (value instanceof String || isValidDateFormat(strValue)) {
            return strValue;
        }
        
        if (value instanceof Date) {
            return formatDate((Date) value);
        }
        
        return strValue;
    }
    

    private String formatSearchForDateComparison(String searchQuery) {
        if (searchQuery == null || searchQuery.trim().isEmpty()) return null;
        
        String trimmedQuery = searchQuery.trim();
        
        // If already in correct format, return as-is
        if (isValidDateFormat(trimmedQuery)) {
            return trimmedQuery;
        }
        
        // Try to parse and reformat
        try {
            SimpleDateFormat sdf = new SimpleDateFormat(DATE_FORMAT);
            sdf.setLenient(false);
            Date parsedDate = sdf.parse(trimmedQuery);
            return sdf.format(parsedDate);
        } catch (Exception e) {
            // Return exact string for direct matching
            return trimmedQuery;
        }
    }

    private boolean isValidDateFormat(String dateStr) {
        if (dateStr == null || dateStr.trim().isEmpty()) return false;
        try {
            SimpleDateFormat sdf = new SimpleDateFormat(DATE_FORMAT);
            sdf.setLenient(false);
            Date parsed = sdf.parse(dateStr.trim());
            return sdf.format(parsed).equals(dateStr.trim());
        } catch (Exception e) {
            return false;
        }
    }

    private Map<String, Object> buildResponseFromList(List<Map<String, Object>> pageData, int page, int size, int totalRecords, int totalPages) {
        Map<String, Object> response = new HashMap<>();
        response.put("currentPage", page);
        response.put("pageSize", size);
        response.put("totalRecords", totalRecords);
        response.put("totalPages", totalPages);
        response.put("data", pageData);
        return response;
    }// helper used when filtering in-memory

    // POs per UPL lookup query in loadActiveUplLines.
    private static final int UPL_LOOKUP_PO_BATCH = 200;

    /**
     * The ACTIVE UPL rows of the request lines, keyed "poNumber-poLineNumber-uplLine".
     *
     * Only ACTIVE revisions (DELETED = superseded, PENDING = unapproved change request) - without
     * this, every revision of a revised UPL line came back and the first one (usually the older
     * DELETED row) supplied the price, e.g. understating Request Amount (SAR).
     *
     * The lookup is three independent IN lists, which match every PO x line x UPL line
     * combination, not just the pairs the requests use. With one query for every request (the
     * Full Aging Report loads ~10k), that pulled in most of the UPL table. Querying a batch of
     * POs at a time with only those POs' lines keeps each result close to what is needed, and
     * rows for keys no request line uses are dropped.
     */
    private Map<String, List<tb_PurchaseOrderUPL>> loadActiveUplLines(List<DCCLineItem> lineItems) {
        Map<String, List<DCCLineItem>> linesByPo = lineItems.stream()
                .filter(ln -> ln.getPoId() != null && ln.getLineNumber() != null && ln.getUplLineNumber() != null)
                .collect(Collectors.groupingBy(DCCLineItem::getPoId));
        Set<String> neededKeys = new HashSet<>();
        linesByPo.values().forEach(lines -> lines.forEach(ln ->
                neededKeys.add(ln.getPoId() + "-" + ln.getLineNumber() + "-" + ln.getUplLineNumber())));

        Map<String, List<tb_PurchaseOrderUPL>> uplMap = new HashMap<>();
        List<String> poNumbers = new ArrayList<>(linesByPo.keySet());
        for (int from = 0; from < poNumbers.size(); from += UPL_LOOKUP_PO_BATCH) {
            List<String> batch = poNumbers.subList(from, Math.min(from + UPL_LOOKUP_PO_BATCH, poNumbers.size()));
            Set<String> lineNumbers = new HashSet<>();
            Set<String> uplLines = new HashSet<>();
            for (String po : batch) {
                for (DCCLineItem ln : linesByPo.get(po)) {
                    lineNumbers.add(ln.getLineNumber());
                    uplLines.add(ln.getUplLineNumber());
                }
            }
            for (tb_PurchaseOrderUPL upl : tbPurchaseOrderUPLRepo.findByPoNumberInAndPoLineNumberInAndUplLineInAndStatus(
                    batch, lineNumbers, uplLines, "ACTIVE")) {
                String key = upl.getPoNumber() + "-" + upl.getPoLineNumber() + "-" + upl.getUplLine();
                if (neededKeys.contains(key)) {
                    uplMap.computeIfAbsent(key, k -> new ArrayList<>()).add(upl);
                }
            }
        }
        return uplMap;
    }

    private Map<String, Object> preloadRelatedData(List<DCC> dccList) {
        Map<String, Object> result = new HashMap<>();
        Set<String> poNumbers = dccList.stream().map(DCC::getPoNumber).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> dccIds = dccList.stream().map(dcc -> String.valueOf(dcc.getRecordNo())).collect(Collectors.toSet());

        // Preload Purchase Orders
        List<tbPurchaseOrder> poList = purchaseOrderRepository.findByPoNumberIn(poNumbers);
        Map<String, tbPurchaseOrder> poMapByPoNumber = new HashMap<>();
        Map<String, tbPurchaseOrder> poByNumberLine = new HashMap<>();
        for (tbPurchaseOrder po : poList) {
            if (po.getPoNumber() != null) {
                poMapByPoNumber.putIfAbsent(po.getPoNumber(), po);
                if (po.getLineNumber() != null) {
                    poByNumberLine.put(po.getPoNumber() + "-" + po.getLineNumber(), po);
                }
            }
        }
        result.put("poMapByPoNumber", poMapByPoNumber);
        result.put("poByNumberLine", poByNumberLine);

        // Preload Line Items
        List<DCCLineItem> allLineItems = dccLineRepo.findByDccIdIn(dccIds);
        Map<String, List<DCCLineItem>> lineItemsMap = allLineItems.stream()
                .collect(Collectors.groupingBy(DCCLineItem::getDccId));
        result.put("lineItemsMap", lineItemsMap);

        // Preload UPLs
        result.put("uplMap", loadActiveUplLines(allLineItems));

        // Preload Approval Requests
        Map<Integer, tbCategoryApprovalRequests> approvalRequestMap = tbCategoryApprovalRequestsRepo
                .findByAcceptanceRequestRecordNoInOrderByRecordDateTimeDescRecordNoDesc(dccIds.stream().map(Integer::parseInt).collect(Collectors.toList()))
                .stream().collect(Collectors.toMap(tbCategoryApprovalRequests::getAcceptanceRequestRecordNo, req -> req, (r1, r2) -> r1));

        // Preload Approvals
        Set<Integer> approvalRecordNos = approvalRequestMap.values().stream().map(tbCategoryApprovalRequests::getRecordNo).collect(Collectors.toSet());
        Map<Integer, List<tbCategoryApprovals>> approvalsMap = tbCategoryApprovalsRepo.findByApprovalRecordIdIn(approvalRecordNos)
                .stream().collect(Collectors.groupingBy(tbCategoryApprovals::getApprovalRecordId));
        result.put("approvalsMap", approvalsMap);
        result.put("approvalRequestMap", approvalRequestMap);

        // Preload Users
        Set<String> usernames = new HashSet<>();
        dccList.forEach(dcc -> Optional.ofNullable(dcc.getCreatedBy()).ifPresent(usernames::add));
        approvalsMap.values().forEach(approvals -> approvals.forEach(a -> Optional.ofNullable(a.getApproverName()).ifPresent(usernames::add)));
        Map<String, User> userMap = userAccountRepo.findByUsernameIn(usernames)
                .stream().collect(Collectors.toMap(User::getUsername, u -> u, (u1, u2) -> u1));
        result.put("userMap", userMap);

        // Preload Departments
        Set<Long> depIds = userMap.values().stream().map(User::getDepartmentId).filter(Objects::nonNull).map(Integer::longValue).collect(Collectors.toSet());
        Map<Long, departmentsdata> depMap = tbDepartmentRepo.findAllById(depIds)
                .stream().collect(Collectors.toMap(departmentsdata::getRecordNo, d -> d));
        result.put("departmentsMap", depMap);

        return result;
    }

    private Map<String, Object> buildGroupedRow(
            DCC dcc, Map<String, tbPurchaseOrder> poMap, Map<String, List<DCCLineItem>> lineItemsMap,
            Map<Integer, tbCategoryApprovalRequests> approvalRequestMap, Map<Integer, List<tbCategoryApprovals>> approvalsMap,
            Map<String, User> userMap, Map<String, List<tb_PurchaseOrderUPL>> uplMap, Map<String, tbPurchaseOrder> poByNumberLine,
            Map<Long, departmentsdata> depMap) {
        Map<String, Object> row = new LinkedHashMap<>();
        tbPurchaseOrder po = poMap.get(dcc.getPoNumber());
        List<DCCLineItem> lineItems = lineItemsMap.getOrDefault(String.valueOf(dcc.getRecordNo()), Collections.emptyList());
        tbCategoryApprovalRequests approvalRequest = approvalRequestMap.get((int) dcc.getRecordNo());
        DCCLineItem ln = lineItems.isEmpty() ? null : lineItems.get(0);

        // DCC fields
        row.put("dccId", Optional.ofNullable(dcc.getDccId()).orElse(String.valueOf(dcc.getRecordNo())));
        row.put("recordNo", dcc.getRecordNo());
        row.put("projectName", determineProjectName(dcc, po));
        row.put("newProjectName", po != null ? po.getNewProjectName() : null);
        row.put("vendorComment", dcc.getVendorComment());
        row.put("vendorName", dcc.getVendorName());
        row.put("vendorEmail", dcc.getVendorEmail());
        row.put("supplierId", po != null ? po.getVendorNumber() : null);
        row.put("dccCreatedDate", formatDate(dcc.getCreatedDate()));
        row.put("dateApproved", formatDate(approvalRequest != null ? approvalRequest.getApprovedDate() : null));
        row.put("poNumber", dcc.getPoNumber());
        row.put("dccAcceptanceType", dcc.getAcceptanceType());
        row.put("dccStatus", dcc.getStatus());
        // Zain users only: AgingReportController / ExportsController drop it for vendors
        row.put("isReceived", dcc.getIsReceived());
        row.put("vendorNumber", po != null ? po.getVendorNumber() : dcc.getVendorNumber());

        // Currency determination
        String currency = lineItems.stream()
                .filter(lnItem -> lnItem.getUplLineNumber() != null && lnItem.getLineNumber() != null && lnItem.getPoId() != null)
                .map(lnItem -> uplMap.getOrDefault(lnItem.getPoId() + "-" + lnItem.getLineNumber() + "-" + lnItem.getUplLineNumber(), Collections.emptyList()))
                .filter(upls -> !upls.isEmpty())
                .map(upls -> upls.get(0).getCurrency())
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(dcc.getCurrency());
        row.put("currency", currency);

        // Total delivered quantity
        double totalDeliveredQty = lineItems.stream()
                .filter(li -> !Arrays.asList("incomplete", "rejected").contains(dcc.getStatus()))
                .mapToDouble(DCCLineItem::getDeliveredQty)
                .sum();
        row.put("totalDeliveredQty", totalDeliveredQty);
        row.put("uplacptRequestValue", totalDeliveredQty);

        // Total unit price
        BigDecimal totalUnitPrice = lineItems.stream()
                .filter(lnItem -> lnItem.getUplLineNumber() != null && lnItem.getLineNumber() != null && lnItem.getPoId() != null)
                .flatMap(lnItem -> uplMap.getOrDefault(lnItem.getPoId() + "-" + lnItem.getLineNumber() + "-" + lnItem.getUplLineNumber(), Collections.emptyList()).stream()
                        .map(upl -> BigDecimal.valueOf(lnItem.getDeliveredQty()).multiply(BigDecimal.valueOf(upl.getUplLineUnitPrice()))))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        row.put("totalUnitPrice", totalUnitPrice);

        // Line item details
        row.put("lnLocationName", ln != null ? ln.getLocationName() : null);
        row.put("lnScopeOfWork", ln != null ? ln.getScopeOfWork() : null);
        row.put("lnInserviceDate", formatDate(ln != null ? ln.getDateInService() : null));

        // Aging calculations
        List<tbCategoryApprovals> approvals = approvalRequest != null ? approvalsMap.getOrDefault(approvalRequest.getRecordNo(), Collections.emptyList()) : Collections.emptyList();
        String userAging = calculateUserAgingCustom(dcc, approvalRequest, approvals);
        String totalAging = calculateTotalAgingCustom(dcc, approvalRequest, approvals);
        row.put("userAging", userAging);
        row.put("totalAging", totalAging);
        row.put("userAgingInDays", extractDaysFromAging(userAging));
        row.put("totalAgingInDays", extractDaysFromAging(totalAging));

        // Request Amount SAR
        Double requestAmountSAR = calculateRequestAmountSAR(lineItems, uplMap, poByNumberLine);
        row.put("requestAmountSAR", requestAmountSAR);
        row.put("poId", po != null ? po.getPoNumber() : dcc.getPoNumber());

        // Created By details
        String createdByFullName = Optional.ofNullable(userMap.get(dcc.getCreatedBy())).map(User::getFullName).orElse(null);
        row.put("createdBy", createdByFullName);
        row.put("requestedBy", createdByFullName);
        row.put("createdByName", createdByFullName);

        // Approval Info
        ApprovalInfo approvalInfo = calculateApprovalInfo(approvals, userMap, depMap);
        row.put("approvalCount", approvalInfo.approvalCount);
        row.put("approverComment", approvalInfo.approverComment);
        row.put("pendingApprovers", approvalInfo.pendingApproverFullName);
        row.put("departmentName", approvalInfo.pendingApproverDepartmentName);

        return row;
    }

    private String determineProjectName(DCC dcc, tbPurchaseOrder po) {
        return Optional.ofNullable(po)
                .map(p -> Optional.ofNullable(p.getNewProjectName()).filter(name -> !name.trim().isEmpty())
                        .orElse(Optional.ofNullable(p.getProjectName()).filter(name -> !name.trim().isEmpty()).orElse(null)))
                .orElse(dcc.getProjectName());
    }

private ApprovalInfo calculateApprovalInfo(List<tbCategoryApprovals> approvals, Map<String, User> userMap, Map<Long, departmentsdata> depMap) {
    ApprovalInfo info = new ApprovalInfo();

    // If there are no approvals at all, return with explicit fallback and zero count
    if (approvals == null || approvals.isEmpty()) {
        info.pendingApproverFullName = "No approver";
        info.approvalCount = 0;
        return info;
    }

    // Sort by recordDateTime ASC using existing helper ensureLocalDateTime
    List<tbCategoryApprovals> sorted = approvals.stream()
            .filter(Objects::nonNull)
            .sorted(Comparator.comparing(a -> {
                try {
                    LocalDateTime dt = ensureLocalDateTime(a.getRecordDateTime());
                    return dt == null ? LocalDateTime.MAX : dt;
                } catch (Exception e) {
                    return LocalDateTime.MAX;
                }
            }))
            .collect(Collectors.toList());

    // Find the pending approver only when:
    // status == "pending" AND approvalStatus == "readyforapproval"
    tbCategoryApprovals pendingApprover = sorted.stream()
            .filter(a -> "pending".equalsIgnoreCase(Optional.ofNullable(a.getStatus()).orElse("").trim()))
            .filter(a -> "readyforapproval".equalsIgnoreCase(Optional.ofNullable(a.getApprovalStatus()).orElse("").trim()))
            .findFirst()
            .orElse(null);

    if (pendingApprover != null) {
        info.approvalCount = (int) sorted.stream()
                .filter(a -> "pending".equalsIgnoreCase(Optional.ofNullable(a.getStatus()).orElse("").trim()))
                .count();

        String approverName = Optional.ofNullable(pendingApprover.getApproverName()).orElse("").trim();
        if (!approverName.isEmpty()) {
            User pendingUser = userMap.get(approverName);
            if (pendingUser != null) {
                info.pendingApproverFullName = Optional.ofNullable(pendingUser.getFullName()).filter(s -> !s.trim().isEmpty()).orElse(approverName);
                Optional.ofNullable(pendingUser.getDepartmentId())
                        .map(Integer::longValue)
                        .map(depMap::get)
                        .ifPresent(dep -> info.pendingApproverDepartmentName = dep.getDeptName());
            } else {
                info.pendingApproverFullName = approverName;
            }
        } else {
            info.pendingApproverFullName = "No approver";
            info.approvalCount = 0;
        }
    } else {
        info.pendingApproverFullName = "No approver";
        info.approvalCount = 0;
    }

    // approverComment: keep previous behavior — latest comment from non-pending/active approvals
    info.approverComment = sorted.stream()
            .filter(al -> {
                String apprStatus = Optional.ofNullable(al.getApprovalStatus()).orElse("").trim().toLowerCase();
                // exclude approvals that are still pending/active
                return !("pending".equalsIgnoreCase(Optional.ofNullable(al.getStatus()).orElse("").trim())
                        && "readyforapproval".equals(apprStatus));
            })
            .map(tbCategoryApprovals::getComments)
            .filter(Objects::nonNull)
            .reduce((first, second) -> second)
            .orElse(null);

    return info;
} private Map<String, Object> buildResponse(Page<DCC> pagedDcc, List<Map<String, Object>> groupedResults, int page, int size) {
        Map<String, Object> response = new HashMap<>();
        response.put("currentPage", page);
        response.put("pageSize", size);
        response.put("totalRecords", pagedDcc.getTotalElements());
        response.put("totalPages", pagedDcc.getTotalPages());
        response.put("data", groupedResults);
        return response;
    }

    private int extractDaysFromAging(String agingString) {
        if (agingString == null || agingString.trim().isEmpty()) return 0;
        try {
            return Integer.parseInt(agingString.trim().split("\\s+")[0]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

/**
 * Sum over the request's lines of:
 *   UPL line:     uplLineUnitPrice (ACTIVE UPL row) * deliveredQty
 *   non-UPL line: tb_PurchaseOrder.unitPriceInSAR (same PO + line) * deliveredQty
 */
private Double calculateRequestAmountSAR(List<DCCLineItem> lineItems, Map<String, List<tb_PurchaseOrderUPL>> uplMap,
                                         Map<String, tbPurchaseOrder> poByNumberLine) {
    if (lineItems == null || lineItems.isEmpty()) return 0.0;
    return lineItems.stream()
        .filter(li -> li.getPoId() != null && li.getLineNumber() != null)
        .mapToDouble(li -> {
            boolean isUpl = li.getUplLineNumber() != null && !li.getUplLineNumber().trim().isEmpty();
            if (!isUpl) {
                tbPurchaseOrder po = poByNumberLine != null ? poByNumberLine.get(li.getPoId() + "-" + li.getLineNumber()) : null;
                return po != null ? po.getUnitPriceInSAR() * li.getDeliveredQty() : 0.0;
            }
            String key = li.getPoId() + "-" + li.getLineNumber() + "-" + li.getUplLineNumber();
            List<tb_PurchaseOrderUPL> upls = uplMap.getOrDefault(key, Collections.emptyList());
            if (upls.isEmpty()) return 0.0;
            // uplLineUnitPrice * deliveredQty — same formula as acceptanceReceivingRequestReport
            return upls.get(0).getUplLineUnitPrice() * li.getDeliveredQty();
        })
        .sum();
}

    private String formatDate(Date date) {
        return date == null ? null : new SimpleDateFormat(DATE_FORMAT).format(date);
    }


private String calculateUserAgingCustom(DCC dcc, tbCategoryApprovalRequests latestApprovalReq, List<tbCategoryApprovals> approvals) {
    String defaultAging = "0 days 0 hrs 0 mins";
    if (latestApprovalReq == null) return defaultAging;

    final ZoneId KSA = ZoneId.of("Asia/Riyadh");
    LocalDateTime now = LocalDateTime.now(KSA);

    // helper to convert various temporal types into a KSA LocalDateTime
    java.util.function.Function<Object, LocalDateTime> toKsaLocalDateTime = obj -> {
        if (obj == null) return null;
        if (obj instanceof LocalDateTime) return (LocalDateTime) obj;
        if (obj instanceof java.time.LocalDate) return ((java.time.LocalDate) obj).atStartOfDay();
        if (obj instanceof java.util.Date) {
            return ((java.util.Date) obj).toInstant().atZone(KSA).toLocalDateTime();
        }
        if (obj instanceof String) {
            try {
                return LocalDateTime.parse((String) obj);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    };

    List<tbCategoryApprovals> sortedApprovals = new ArrayList<>(approvals == null ? Collections.emptyList() : approvals);
    sortedApprovals.sort(Comparator.comparing(a -> {
        LocalDateTime dt = toKsaLocalDateTime.apply(a.getRecordDateTime());
        return dt == null ? LocalDateTime.MAX : dt;
    }));

    // Find the pending approver: status == "pending" && approvalStatus == "readyForApproval" (case-insensitive)
    tbCategoryApprovals pendingApprover = sortedApprovals.stream()
            .filter(a -> "pending".equalsIgnoreCase(Optional.ofNullable(a.getStatus()).orElse("").trim()))
            .filter(a -> "readyforapproval".equalsIgnoreCase(Optional.ofNullable(a.getApprovalStatus()).orElse("").trim()))
            .findFirst()
            .orElse(null);

    long userAgingMinutes = 0L;
    if (pendingApprover != null) {
        LocalDateTime pendingRecordDateTime = toKsaLocalDateTime.apply(pendingApprover.getRecordDateTime());
        if (pendingRecordDateTime != null) {
            userAgingMinutes = Duration.between(pendingRecordDateTime, now).toMinutes();
        }
    } else {
        // No pending approver found: keep as 0 (consistent with prior behavior)
        userAgingMinutes = 0L;
    }

    return diffToAgingString(userAgingMinutes);
}

private String calculateTotalAgingCustom(DCC dcc, tbCategoryApprovalRequests latestApprovalReq, List<tbCategoryApprovals> approvals) {
    String defaultAging = "0 days 0 hrs 0 mins";
    if (latestApprovalReq == null) return defaultAging;

    final ZoneId KSA = ZoneId.of("Asia/Riyadh");
    LocalDateTime now = LocalDateTime.now(KSA);

    java.util.function.Function<Object, LocalDateTime> toKsaLocalDateTime = obj -> {
        if (obj == null) return null;
        if (obj instanceof LocalDateTime) return (LocalDateTime) obj;
        if (obj instanceof java.time.LocalDate) return ((java.time.LocalDate) obj).atStartOfDay();
        if (obj instanceof java.util.Date) {
            return ((java.util.Date) obj).toInstant().atZone(KSA).toLocalDateTime();
        }
        if (obj instanceof String) {
            try {
                return LocalDateTime.parse((String) obj);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    };

    List<tbCategoryApprovals> sortedApprovals = new ArrayList<>(approvals == null ? Collections.emptyList() : approvals);
    sortedApprovals.sort(Comparator.comparing(a -> {
        LocalDateTime dt = toKsaLocalDateTime.apply(a.getRecordDateTime());
        return dt == null ? LocalDateTime.MAX : dt;
    }));

    if (!sortedApprovals.isEmpty()) {
        LocalDateTime firstRecordDateTime = toKsaLocalDateTime.apply(sortedApprovals.get(0).getRecordDateTime());
        if (firstRecordDateTime != null) {
            long totalMinutes = Duration.between(firstRecordDateTime, now).toMinutes();
            return diffToAgingString(totalMinutes);
        }
    }

    return defaultAging;
}
    private LocalDateTime toLocalDateTime(Date date) {
        if (date == null) return null;
        if (date instanceof java.sql.Date) {
            return ((java.sql.Date) date).toLocalDate().atStartOfDay();
        }
        return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    private LocalDateTime ensureLocalDateTime(Object obj) {
        if (obj == null) return null;
        if (obj instanceof LocalDateTime) return (LocalDateTime) obj;
        if (obj instanceof Date) return toLocalDateTime((Date) obj);
        throw new IllegalArgumentException("Unsupported temporal type: " + obj.getClass());
    }

    private String diffToAgingString(long totalMinutes) {
        long days = totalMinutes / 1440;
        long hours = (totalMinutes % 1440) / 60;
        long mins = totalMinutes % 60;
        return String.format("%d days %d hrs %d mins", days, hours, mins);
    }

    private static class ColumnInfo {
        private final String fieldName;
        private final String type;
        private final EntityType entityType;

        ColumnInfo(String fieldName, String type, EntityType entityType) {
            this.fieldName = fieldName;
            this.type = type;
            this.entityType = entityType;
        }

        String getFieldName() { return fieldName; }
        String getType() { return type; }
        EntityType getEntityType() { return entityType; }
    }

    private enum EntityType {
        DCC, PURCHASE_ORDER, LINE_ITEM, APPROVAL_REQUEST
    }

    private static class ApprovalInfo {
        int approvalCount = 0;
        String approverComment = null;
        String pendingApproverFullName = null;
        String pendingApproverDepartmentName = null;
    }

    public Map<String, Object> getAgingReportWithMultipleFilters(
        String supplierId,
        Map<String, String> filters,
        int page,
        int size) {

        page = Math.max(page, 1);
        size = Math.max(size, 1);

        boolean hasFilters = filters != null && !filters.isEmpty();

        if (hasFilters) {
            // Filtering needs every matching row loaded first (can't filter accurately
            // against just one already-sliced DB page) - see loadAndFilterAgingRows.
            List<Map<String, Object>> filtered = loadAndFilterAgingRows(supplierId, filters, "inprocess", true, GRID_LOAD_WAIT_SECONDS);

            int totalRecords = filtered.size();
            int totalPages = totalRecords == 0 ? 0 : (int) Math.ceil((double) totalRecords / size);
            int fromIndex = Math.max(0, (page - 1) * size);
            int toIndex = Math.min(fromIndex + size, totalRecords);
            List<Map<String, Object>> pageData = fromIndex < toIndex ? filtered.subList(fromIndex, toIndex) : Collections.emptyList();

            return buildResponseFromList(pageData, page, size, totalRecords, totalPages);
        }

        // No filters: real DB-level pagination, no need to load the whole table.
        final String onlyStatus = "inprocess";
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "recordNo"));
        Page<DCC> pagedDcc = (supplierId != null && !"0".equals(supplierId.trim()))
                ? dccRepository.findAllBySupplierVendorAndStatus(supplierId, onlyStatus, pageable)
                : dccRepository.findAllByStatus(onlyStatus, pageable);
        List<DCC> dccList = pagedDcc.getContent();

        if (dccList.isEmpty()) {
            Map<String, Object> emptyResponse = new HashMap<>();
            emptyResponse.put("totalRecords", 0);
            emptyResponse.put("data", Collections.emptyList());
            emptyResponse.put("totalPages", 0);
            emptyResponse.put("pageSize", size);
            emptyResponse.put("currentPage", page);
            return emptyResponse;
        }

        Map<String, Object> preloaded = preloadRelatedData(dccList);

        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poMap = (Map<String, tbPurchaseOrder>) preloaded.get("poMapByPoNumber");
        @SuppressWarnings("unchecked")
        Map<String, List<DCCLineItem>> lineItemsMap = (Map<String, List<DCCLineItem>>) preloaded.get("lineItemsMap");
        @SuppressWarnings("unchecked")
        Map<Integer, tbCategoryApprovalRequests> approvalRequestMap = (Map<Integer, tbCategoryApprovalRequests>) preloaded.get("approvalRequestMap");
        @SuppressWarnings("unchecked")
        Map<Integer, List<tbCategoryApprovals>> approvalsMap = (Map<Integer, List<tbCategoryApprovals>>) preloaded.get("approvalsMap");
        @SuppressWarnings("unchecked")
        Map<String, User> userMap = (Map<String, User>) preloaded.get("userMap");
        @SuppressWarnings("unchecked")
        Map<String, List<tb_PurchaseOrderUPL>> uplMap = (Map<String, List<tb_PurchaseOrderUPL>>) preloaded.get("uplMap");
        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poByNumberLine = (Map<String, tbPurchaseOrder>) preloaded.get("poByNumberLine");
        @SuppressWarnings("unchecked")
        Map<Long, departmentsdata> depMap = (Map<Long, departmentsdata>) preloaded.get("departmentsMap");

        List<Map<String, Object>> groupedResults = dccList.stream()
                .map(dcc -> buildGroupedRow(dcc, poMap, lineItemsMap, approvalRequestMap, approvalsMap,
                        userMap, uplMap, poByNumberLine, depMap))
                .collect(Collectors.toList());

        return buildResponse(pagedDcc, groupedResults, page, size);
    }

    /**
     * Used by the export job worker (RQ: stream-export rollout) - always returns the
     * FULL matching row set, unpaginated, regardless of whether filters is empty
     * ("export everything currently in scope" rather than "one grid page").
     */
    public List<Map<String, Object>> getAgingReportForExport(String supplierId, Map<String, String> filters) {
        return loadAndFilterAgingRows(supplierId, filters, "inprocess", true, EXPORT_LOAD_WAIT_SECONDS);
    }

    /**
     * Returns every aging row for the supplier/status that matches the filters (never
     * paginated - filtering has to see the whole candidate set to be accurate). Shared
     * by the interactive filtered-fetch path and the export path, which both need the
     * identical "everything that matches" result - export just skips the final
     * page-slice the fetch path applies afterward.
     *
     * Filters on real columns are first applied in the database (see
     * AgingReportDccSpecifications) so only candidate DCCs get built; matchesFilter /
     * matchesDateRanges then make the final decision on those rows exactly as before.
     * Filters only on computed columns (aging, approvals, amounts) still need every
     * row, which comes from the short-lived cache.
     */
    private List<Map<String, Object>> loadAndFilterAgingRows(
            String supplierId, Map<String, String> filters, String status, boolean excludeStatus, long permitWaitSeconds) {

        // Rows can be shared through the cache, and callers mutate what they get back
        // (SlaNotificationService adds a key, export sorts the list) - hand out copies.
        if (filters == null || filters.isEmpty()) {
            return getCachedAgingRows(supplierId, status, excludeStatus, permitWaitSeconds).stream()
                    .map(LinkedHashMap::new).collect(Collectors.toList());
        }

        // Date range filters (e.g. "dccCreatedDateStart"/"dccCreatedDateEnd") have no single-column
        // mapping of their own - routing them through matchesFilter below would treat them as an
        // unknown column and reject every row. Split them out and handle with matchesDateRanges instead.
        Map<String, String> rangeFilters = new HashMap<>();
        Map<String, String> regularFilters = new HashMap<>();
        for (Map.Entry<String, String> e : filters.entrySet()) {
            String key = e.getKey();
            String base = key.endsWith("Start") ? key.substring(0, key.length() - "Start".length())
                    : key.endsWith("End") ? key.substring(0, key.length() - "End".length())
                    : null;
            if (base != null && isDateColumnName(base)) {
                rangeFilters.put(key, e.getValue());
            } else {
                regularFilters.put(key, e.getValue());
            }
        }

        Specification<DCC> narrowing = AgingReportDccSpecifications.narrowing(regularFilters, rangeFilters, this::rowKeyOf);
        List<Map<String, Object>> candidateRows;
        if (narrowing == null) {
            candidateRows = getCachedAgingRows(supplierId, status, excludeStatus, permitWaitSeconds);
        } else {
            // A full row set already in the cache is cheaper than another query.
            List<Map<String, Object>> cached = peekFreshCachedAgingRows(supplierId, status, excludeStatus);
            candidateRows = cached != null
                    ? cached
                    : loadNarrowedAgingRows(supplierId, status, excludeStatus, narrowing, permitWaitSeconds);
        }

        return candidateRows.stream()
                .filter(row -> regularFilters.entrySet().stream().allMatch(filterEntry -> {
                    String searchQuery = filterEntry.getValue();
                    if (searchQuery == null || searchQuery.trim().isEmpty()) {
                        return true;
                    }
                    return matchesFilter(row, filterEntry.getKey(), searchQuery);
                }))
                .filter(row -> matchesDateRanges(row, rangeFilters))
                .map(LinkedHashMap::new)
                .collect(Collectors.toList());
    }

    /**
     * Returns every built row for the supplier/status, from the short-lived cache
     * when possible. Only one thread builds a given key; others asking for the same
     * key while it is being built wait for that result instead of starting their own.
     *
     * @throws AgingReportBusyException if no load slot frees up within permitWaitSeconds.
     */
    private List<Map<String, Object>> getCachedAgingRows(
            String supplierId, String status, boolean excludeStatus, long permitWaitSeconds) {

        String cacheKey = agingRowsCacheKey(supplierId, status, excludeStatus);
        long ttlMillis = TimeUnit.SECONDS.toMillis(agingRowsCacheTtlSeconds);

        long now = System.currentTimeMillis();
        agingRowsCache.entrySet().removeIf(e -> e.getValue().isExpired(now, ttlMillis));

        CachedAgingRows entry = new CachedAgingRows();
        CachedAgingRows existing = agingRowsCache.putIfAbsent(cacheKey, entry);
        if (existing != null) {
            return awaitCachedRows(existing, permitWaitSeconds + MAX_LOAD_SECONDS);
        }

        try {
            List<Map<String, Object>> rows = Collections.unmodifiableList(withAgingLoadPermit(
                    "all rows supplierId=" + supplierId + " status=" + status + " excludeStatus=" + excludeStatus,
                    permitWaitSeconds,
                    () -> loadAllAgingRows(supplierId, status, excludeStatus)));
            entry.loadedAtMillis = System.currentTimeMillis();
            entry.rows.complete(rows);
            return rows;
        } catch (Throwable ex) {
            // Any failure, including an Error such as OutOfMemoryError, must complete the entry:
            // an entry left incomplete would never expire and every later request would wait on it.
            agingRowsCache.remove(cacheKey, entry);
            entry.rows.completeExceptionally(ex);
            throw ex;
        }
    }

    // The cached full row set if one has finished loading and is still fresh, else null.
    private List<Map<String, Object>> peekFreshCachedAgingRows(String supplierId, String status, boolean excludeStatus) {
        CachedAgingRows entry = agingRowsCache.get(agingRowsCacheKey(supplierId, status, excludeStatus));
        if (entry == null || !entry.rows.isDone() || entry.rows.isCompletedExceptionally()
                || entry.isExpired(System.currentTimeMillis(), TimeUnit.SECONDS.toMillis(agingRowsCacheTtlSeconds))) {
            return null;
        }
        return entry.rows.join();
    }

    private String agingRowsCacheKey(String supplierId, String status, boolean excludeStatus) {
        String supplierKey = (supplierId != null && !"0".equals(supplierId.trim())) ? supplierId.trim() : "ALL";
        return supplierKey + "|" + status + "|" + excludeStatus;
    }

    // Same key resolution as matchesFilter / matchesDateRange.
    private String rowKeyOf(String filterKey) {
        ColumnInfo mapping = getColumnInfoInsensitive(filterKey);
        return (mapping != null && mapping.getFieldName() != null && !mapping.getFieldName().trim().isEmpty())
                ? mapping.getFieldName()
                : filterKey;
    }

    private List<Map<String, Object>> loadNarrowedAgingRows(String supplierId, String status, boolean excludeStatus,
            Specification<DCC> narrowing, long permitWaitSeconds) {
        return withAgingLoadPermit(
                "narrowed rows supplierId=" + supplierId + " status=" + status + " excludeStatus=" + excludeStatus,
                permitWaitSeconds,
                // Ascending recordNo: the order the unpaged full-load queries return rows in,
                // so filtered pages keep the same row order as before.
                () -> buildAgingRows(dccRepository.findAll(
                        AgingReportDccSpecifications.inReportScope(supplierId, status, excludeStatus).and(narrowing),
                        Sort.by(Sort.Direction.ASC, "recordNo"))));
    }

    private List<Map<String, Object>> awaitCachedRows(CachedAgingRows entry, long timeoutSeconds) {
        try {
            return entry.rows.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            logger.warn("Gave up after {}s waiting for another request's aging report load", timeoutSeconds);
            throw new AgingReportBusyException("The aging report is taking too long to load. Please try again in a few minutes.");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AgingReportBusyException("Interrupted while waiting for the aging report to load.");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("Aging report load failed", cause);
        }
    }

    private List<Map<String, Object>> withAgingLoadPermit(
            String description, long permitWaitSeconds, Supplier<List<Map<String, Object>>> load) {

        boolean acquired;
        try {
            acquired = agingLoadPermits.tryAcquire(permitWaitSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AgingReportBusyException("Interrupted while waiting for the aging report to load.");
        }
        if (!acquired) {
            logger.warn("Aging report load refused: {} loads already running ({})", maxConcurrentAgingLoads, description);
            throw new AgingReportBusyException("The aging report is busy. Please try again in a moment.");
        }

        long startedAt = System.currentTimeMillis();
        int rowCount = -1;
        try {
            List<Map<String, Object>> rows = load.get();
            rowCount = rows.size();
            return rows;
        } finally {
            agingLoadPermits.release();
            logger.info("Aging report {} built: {} rows in {} ms", description, rowCount,
                    System.currentTimeMillis() - startedAt);
        }
    }

    private List<Map<String, Object>> loadAllAgingRows(String supplierId, String status, boolean excludeStatus) {
        Pageable unpaged = Pageable.unpaged();
        Page<DCC> pagedDcc = excludeStatus
                ? ((supplierId != null && !"0".equals(supplierId.trim()))
                        ? dccRepository.findAllBySupplierVendorAndStatus(supplierId, status, unpaged)
                        : dccRepository.findAllByStatus(status, unpaged))
                : ((supplierId != null && !"0".equals(supplierId.trim()))
                        ? dccRepository.findAllBySupplierVendorAndStatusNot(supplierId, status, unpaged)
                        : dccRepository.findAllByStatusNot(status, unpaged));
        return buildAgingRows(pagedDcc.getContent());
    }

    private List<Map<String, Object>> buildAgingRows(List<DCC> dccList) {
        if (dccList.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, Object> preloaded = preloadRelatedData(dccList);

        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poMap = (Map<String, tbPurchaseOrder>) preloaded.get("poMapByPoNumber");
        @SuppressWarnings("unchecked")
        Map<String, List<DCCLineItem>> lineItemsMap = (Map<String, List<DCCLineItem>>) preloaded.get("lineItemsMap");
        @SuppressWarnings("unchecked")
        Map<Integer, tbCategoryApprovalRequests> approvalRequestMap = (Map<Integer, tbCategoryApprovalRequests>) preloaded.get("approvalRequestMap");
        @SuppressWarnings("unchecked")
        Map<Integer, List<tbCategoryApprovals>> approvalsMap = (Map<Integer, List<tbCategoryApprovals>>) preloaded.get("approvalsMap");
        @SuppressWarnings("unchecked")
        Map<String, User> userMap = (Map<String, User>) preloaded.get("userMap");
        @SuppressWarnings("unchecked")
        Map<String, List<tb_PurchaseOrderUPL>> uplMap = (Map<String, List<tb_PurchaseOrderUPL>>) preloaded.get("uplMap");
        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poByNumberLine = (Map<String, tbPurchaseOrder>) preloaded.get("poByNumberLine");
        @SuppressWarnings("unchecked")
        Map<Long, departmentsdata> depMap = (Map<Long, departmentsdata>) preloaded.get("departmentsMap");

        return dccList.stream()
                .map(dcc -> buildGroupedRow(dcc, poMap, lineItemsMap, approvalRequestMap, approvalsMap,
                        userMap, uplMap, poByNumberLine, depMap))
                .collect(Collectors.toList());
    }

    private boolean isDateColumnName(String columnName) {
        ColumnInfo info = getColumnInfoInsensitive(columnName);
        return info != null && "date".equals(info.getType());
    }

    // Groups "<field>Start"/"<field>End" entries by field, then checks each field's row value
    // falls within its [start, end] bound (a missing bound is unbounded on that side).
    private boolean matchesDateRanges(Map<String, Object> row, Map<String, String> rangeFilters) {
        if (rangeFilters.isEmpty()) {
            return true;
        }
        Map<String, String[]> boundsByColumn = new HashMap<>();
        for (Map.Entry<String, String> e : rangeFilters.entrySet()) {
            String key = e.getKey();
            boolean isStart = key.endsWith("Start");
            String base = isStart ? key.substring(0, key.length() - "Start".length())
                    : key.substring(0, key.length() - "End".length());
            String[] bounds = boundsByColumn.computeIfAbsent(base, k -> new String[2]);
            if (isStart) {
                bounds[0] = e.getValue();
            } else {
                bounds[1] = e.getValue();
            }
        }
        for (Map.Entry<String, String[]> e : boundsByColumn.entrySet()) {
            if (!matchesDateRange(row, e.getKey(), e.getValue()[0], e.getValue()[1])) {
                return false;
            }
        }
        return true;
    }

    // Row date values are stored pre-formatted as DATE_FORMAT ("d-MMM-yyyy", see formatDate());
    // range bounds arrive from the frontend dialog as ISO "yyyy-MM-dd".
    private boolean matchesDateRange(Map<String, Object> row, String columnName, String startValue, String endValue) {
        boolean hasStart = startValue != null && !startValue.trim().isEmpty();
        boolean hasEnd = endValue != null && !endValue.trim().isEmpty();
        if (!hasStart && !hasEnd) {
            return true;
        }
        ColumnInfo mapping = getColumnInfoInsensitive(columnName);
        String targetKey = (mapping != null && mapping.getFieldName() != null && !mapping.getFieldName().trim().isEmpty())
                ? mapping.getFieldName()
                : columnName;
        Object value = row.get(targetKey);
        if (value == null) {
            return false;
        }
        try {
            java.util.Date rowDate = new SimpleDateFormat(DATE_FORMAT).parse(value.toString().trim());
            java.text.SimpleDateFormat isoFmt = new java.text.SimpleDateFormat("yyyy-MM-dd");
            if (hasStart && rowDate.before(isoFmt.parse(startValue.trim()))) {
                return false;
            }
            if (hasEnd && rowDate.after(isoFmt.parse(endValue.trim()))) {
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public Map<String, Object> getFullAgingReport(
            String supplierId, String columnName, String searchQuery, int page, int size) {

        logger.debug("Fetching aging report for supplierId={} page={} size={}", supplierId, page, size);
        page = Math.max(page, 1);
        size = Math.max(size, 1);

        final String excludedStatus = "incomplete";
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "recordNo"));

        // Fast! Only get single page from DB, filtering by supplier in DB if set
        Page<DCC> dccPage = (supplierId != null && !"0".equals(supplierId.trim()))
                ? dccRepository.findAllBySupplierVendorAndStatusNot(supplierId, excludedStatus, pageable)
                : dccRepository.findAllByStatusNot(excludedStatus, pageable);

        List<DCC> dccList = dccPage.getContent();

        if (dccList.isEmpty()) {
            logger.info("No DCC records found for supplierId={} page={} size={}", supplierId, page, size);
            return buildResponseFromList(Collections.emptyList(), page, size, 0, 0);
        }

        // Efficient batch preload for only records on this page
        Map<String, Object> preloaded = preloadRelatedData(dccList);

        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poMap = (Map<String, tbPurchaseOrder>) preloaded.get("poMapByPoNumber");
        @SuppressWarnings("unchecked")
        Map<String, List<DCCLineItem>> lineItemsMap = (Map<String, List<DCCLineItem>>) preloaded.get("lineItemsMap");
        @SuppressWarnings("unchecked")
        Map<Integer, tbCategoryApprovalRequests> approvalRequestMap = (Map<Integer, tbCategoryApprovalRequests>) preloaded.get("approvalRequestMap");
        @SuppressWarnings("unchecked")
        Map<Integer, List<tbCategoryApprovals>> approvalsMap = (Map<Integer, List<tbCategoryApprovals>>) preloaded.get("approvalsMap");
        @SuppressWarnings("unchecked")
        Map<String, User> userMap = (Map<String, User>) preloaded.get("userMap");
        @SuppressWarnings("unchecked")
        Map<String, List<tb_PurchaseOrderUPL>> uplMap = (Map<String, List<tb_PurchaseOrderUPL>>) preloaded.get("uplMap");
        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poByNumberLine = (Map<String, tbPurchaseOrder>) preloaded.get("poByNumberLine");
        @SuppressWarnings("unchecked")
        Map<Long, departmentsdata> depMap = (Map<Long, departmentsdata>) preloaded.get("departmentsMap");

        List<Map<String, Object>> groupedResults = dccList.stream()
                .map(dcc -> buildGroupedRow(
                        dcc, poMap, lineItemsMap, approvalRequestMap, approvalsMap, userMap,
                        uplMap, poByNumberLine, depMap))
                .collect(Collectors.toList());

        // This method is only ever called with no filter (see AgingReportController -
        // any non-empty filter routes to getFullAgingReportWithMultipleFilters instead,
        // which correctly loads all matching rows before filtering/paginating). A
        // single-column filter-then-paginate branch used to live here too, but it
        // filtered *after* already slicing one DB page, giving wrong totals - removed
        // rather than left as a landmine for a future caller.
        return buildResponse(dccPage, groupedResults, page, size);
    }

    public Map<String, Object> getFullAgingReportWithMultipleFilters(
            String supplierId,
            Map<String, String> filters,
            int page,
            int size) {

        page = Math.max(page, 1);
        size = Math.max(size, 1);

        boolean hasFilters = filters != null && !filters.isEmpty();
        final String excludedStatus = "incomplete";

        if (hasFilters) {
            // Filtering needs every matching row loaded first (can't filter accurately
            // against just one already-sliced DB page) - see loadAndFilterAgingRows.
            List<Map<String, Object>> filtered = loadAndFilterAgingRows(supplierId, filters, excludedStatus, false, GRID_LOAD_WAIT_SECONDS);

            int totalRecords = filtered.size();
            int totalPages = totalRecords == 0 ? 0 : (int) Math.ceil((double) totalRecords / size);
            int fromIndex = Math.max(0, (page - 1) * size);
            int toIndex = Math.min(fromIndex + size, totalRecords);
            List<Map<String, Object>> pageData = fromIndex < toIndex ? filtered.subList(fromIndex, toIndex) : Collections.emptyList();

            return buildResponseFromList(pageData, page, size, totalRecords, totalPages);
        }

        // No filters: real DB-level pagination, no need to load the whole table.
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "recordNo"));
        Page<DCC> pagedDcc = (supplierId != null && !"0".equals(supplierId.trim()))
                ? dccRepository.findAllBySupplierVendorAndStatusNot(supplierId, excludedStatus, pageable)
                : dccRepository.findAllByStatusNot(excludedStatus, pageable);
        List<DCC> dccList = pagedDcc.getContent();

        if (dccList.isEmpty()) {
            Map<String, Object> emptyResponse = new HashMap<>();
            emptyResponse.put("totalRecords", 0);
            emptyResponse.put("data", Collections.emptyList());
            emptyResponse.put("totalPages", 0);
            emptyResponse.put("pageSize", size);
            emptyResponse.put("currentPage", page);
            return emptyResponse;
        }

        Map<String, Object> preloaded = preloadRelatedData(dccList);

        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poMap = (Map<String, tbPurchaseOrder>) preloaded.get("poMapByPoNumber");
        @SuppressWarnings("unchecked")
        Map<String, List<DCCLineItem>> lineItemsMap = (Map<String, List<DCCLineItem>>) preloaded.get("lineItemsMap");
        @SuppressWarnings("unchecked")
        Map<Integer, tbCategoryApprovalRequests> approvalRequestMap = (Map<Integer, tbCategoryApprovalRequests>) preloaded.get("approvalRequestMap");
        @SuppressWarnings("unchecked")
        Map<Integer, List<tbCategoryApprovals>> approvalsMap = (Map<Integer, List<tbCategoryApprovals>>) preloaded.get("approvalsMap");
        @SuppressWarnings("unchecked")
        Map<String, User> userMap = (Map<String, User>) preloaded.get("userMap");
        @SuppressWarnings("unchecked")
        Map<String, List<tb_PurchaseOrderUPL>> uplMap = (Map<String, List<tb_PurchaseOrderUPL>>) preloaded.get("uplMap");
        @SuppressWarnings("unchecked")
        Map<String, tbPurchaseOrder> poByNumberLine = (Map<String, tbPurchaseOrder>) preloaded.get("poByNumberLine");
        @SuppressWarnings("unchecked")
        Map<Long, departmentsdata> depMap = (Map<Long, departmentsdata>) preloaded.get("departmentsMap");

        List<Map<String, Object>> groupedResults = dccList.stream()
                .map(dcc -> buildGroupedRow(dcc, poMap, lineItemsMap, approvalRequestMap, approvalsMap,
                        userMap, uplMap, poByNumberLine, depMap))
                .collect(Collectors.toList());

        return buildResponse(pagedDcc, groupedResults, page, size);
    }

    /**
     * Used by the export job worker (RQ: stream-export rollout) - always returns the
     * FULL matching row set, unpaginated, regardless of whether filters is empty.
     */
    public List<Map<String, Object>> getFullAgingReportForExport(String supplierId, Map<String, String> filters) {
        List<Map<String, Object>> rows = loadAndFilterAgingRows(supplierId, filters, "incomplete", false, EXPORT_LOAD_WAIT_SECONDS);
        rows.sort((a, b) -> Long.compare((Long) b.get("recordNo"), (Long) a.get("recordNo")));
        return rows;
    }

    //  debug method for troubleshooting
    private void debugRow(Map<String, Object> row) {
        System.out.println("=== Row Debug ===");
        row.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> {
                System.out.println(entry.getKey() + ": " + entry.getValue() +
                    " (type: " + (entry.getValue() != null ? entry.getValue().getClass().getSimpleName() : "null") + ")");
            });
        System.out.println("=================");
    }

    // helper methods
    private boolean matchesFilter(Map<String, Object> row, String columnName, String searchQuery) {
        if (searchQuery == null || searchQuery.trim().isEmpty()) {
            return true;
        }

        ColumnInfo mapping = getColumnInfoInsensitive(columnName);
        String targetKey = (mapping != null && mapping.getFieldName() != null && !mapping.getFieldName().trim().isEmpty())
                ? mapping.getFieldName()
                : columnName;

        Object value = row.get(targetKey);
        if (value == null) {
            return false;
        }

        String rawSearch = searchQuery.trim();
        String searchPattern = rawSearch.toLowerCase();

        // Exact match columns - CASE INSENSITIVE
        if (isExactMatchColumn(columnName)) {
            String valueStr = value.toString().trim();
            return valueStr.equalsIgnoreCase(rawSearch);
        }

        // Numeric columns
        if (isNumericColumn(columnName)) {
            try {
                double searchNum = Double.parseDouble(rawSearch);
                if (value instanceof Number) {
                    return Math.abs(((Number) value).doubleValue() - searchNum) < 0.001;
                } else {
                    double valueNum = Double.parseDouble(value.toString().trim());
                    return Math.abs(valueNum - searchNum) < 0.001;
                }
            } catch (NumberFormatException nfe) {
                return false;
            }
        }

        // Date columns - exact match
        if (isDateColumn(columnName, mapping)) {
            String formattedValue = formatValueForDateComparison(value);
            String formattedSearch = formatSearchForDateComparison(rawSearch);
            return formattedValue != null && formattedValue.equals(formattedSearch);
        }

        // Default: case-insensitive contains for other strings
        String valueStr = value.toString().toLowerCase().trim();
        return valueStr.contains(searchPattern);
    }

    // case-insensitive lookup helper
    private ColumnInfo getColumnInfoInsensitive(String key) {
        if (key == null) return null;
        ColumnInfo info = COLUMN_MAPPINGS.get(key);
        if (info != null) return info;
        for (Map.Entry<String, ColumnInfo> e : COLUMN_MAPPINGS.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }
}