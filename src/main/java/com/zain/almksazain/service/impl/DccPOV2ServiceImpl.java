package com.zain.almksazain.service.impl;

import com.zain.almksazain.service.InvoiceVisibility;
import com.zain.almksazain.DTO.DccPOCombinedViewDTO;
import com.zain.almksazain.DTO.DccPOLineItemDTO;
import com.zain.almksazain.DTO.DccPOParentDTO;
import com.zain.almksazain.DTO.DccPOResponseDTO;
import com.zain.almksazain.DTO.ExportPageResult;
import com.zain.almksazain.DTO.request.DccPORequest;
import com.zain.almksazain.exception.DccPOProcessingException;
import com.zain.almksazain.model.*;
import com.zain.almksazain.repo.*;
import com.zain.almksazain.service.DccPOV2Service;
import com.zain.almksazain.serviceImplementors.DccSiteRegionResolver;
import com.zain.almksazain.serviceImplementors.DccSpecification;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.*;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.*;

@Service
public class DccPOV2ServiceImpl implements DccPOV2Service {

    private static final Logger logger = LogManager.getLogger(DccPOV2ServiceImpl.class);
    private static final String DATE_FMT = "d-MMM-yyyy";

    @Autowired private TbDccRepository tbDccRepository;
    @Autowired private TbDccLnRepository tbDccLnRepository;
    @Autowired private TbPurchaseOrderRepository tbPurchaseOrderRepository;
    @Autowired private TbPurchaseOrderUplRepository tbPurchaseOrderUplRepository;
    @Autowired private TbCategoryApprovalRequestsRepository approvalRequestsRepository;
    @Autowired private TbCategoryApprovalsRepository approvalsRepository;
    @Autowired private tbSiteRepo tbSiteRepo;
    @Autowired private InvoiceVisibility invoiceVisibility;

    // ─── PUBLIC API ───────────────────────────────────────────────────────────

@Override
@Async("taskExecutor")
public CompletableFuture<DccPOResponseDTO> getCombinedView(DccPORequest request) {
    // No supplyAsync wrapper needed — @Async wraps this automatically
    int page = Math.max(request.getPage(), 1);
    int size = Math.max(request.getSize(), 1);

    FetchContext ctx = buildFetchContext(request, page, size, false, false);
    List<DccPOCombinedViewDTO> rows = fetchRows(ctx);
    rows = applyInMemoryFilters(rows, request);

    List<DccPOParentDTO> parents = groupIntoParents(rows, ctx.fetchParentOnly);
    if (isVendorRequest(request)) {
        // Received and the invoice number are shown on the Zain (AMU) pages only
        parents.forEach(p -> { p.setIsReceived(null); p.setInvoiceNumber(null); });
    } else if (invoiceHidden(request)) {
        // ...and the invoice number to AMU users and admins only
        parents.forEach(p -> p.setInvoiceNumber(null));
    }

    // long totalRecords = ctx.approverFilteredTotal >= 0
    //         ? ctx.approverFilteredTotal
    //         : ctx.totalFiltered;
    long totalRecords = ctx.totalFiltered;

    DccPOResponseDTO resp = new DccPOResponseDTO();
    resp.setTotalRecords(totalRecords);
    resp.setData(parents);
    resp.setTotalPages((int) Math.ceil((double) totalRecords / size));
    resp.setPageSize(size);
    resp.setCurrentPage(page);
    logger.info("getCombinedView — {} parents, totalRecords={}", parents.size(), totalRecords);
    return CompletableFuture.completedFuture(resp);
}

@Override
@Async("taskExecutor")
public CompletableFuture<ExportPageResult> getExportDataPage(DccPORequest request, int page, int size) {
    // unboundedFetch=false keeps this page's DCC fetch bounded to `size`, so peak
    // memory for an export stays roughly constant regardless of total result-set
    // size; forceFullDetails=true keeps the same full line-item/approval detail
    // the export has always needed (the paginated grid view defaults to
    // parent-only rows, which would be missing columns the export requires).
    FetchContext ctx = buildFetchContext(request, page, size, false, true);
    List<DccPOCombinedViewDTO> rows = fetchRows(ctx);
    rows = applyInMemoryFilters(rows, request);
    if (isVendorRequest(request)) {
        rows.forEach(r -> { r.setIsReceived(null); r.setInvoiceNumber(null); });
    } else if (invoiceHidden(request)) {
        rows.forEach(r -> r.setInvoiceNumber(null));
    }
    boolean hasMore = !ctx.isEmpty && ctx.dccList.size() == size;
    logger.info("getExportDataPage — page={} size={} — {} rows ({} DCC records), hasMore={}",
            page, size, rows.size(), ctx.dccList.size(), hasMore);
    return CompletableFuture.completedFuture(new ExportPageResult(rows, hasMore));
}

    // ─── FETCH CONTEXT ────────────────────────────────────────────────────────

 /**
  * @param unboundedFetch true fetches every matching DCC in one go (no LIMIT) - only ever
  *                        safe for small, hard-filtered result sets; exports must always
  *                        pass false and page through {@code size}-sized chunks instead.
  * @param forceFullDetails true always hydrates line items/UPL/approval detail regardless
  *                          of the recordNo-search special case; exports need this since
  *                          every detail column can appear in the output file.
  */
 private FetchContext buildFetchContext(DccPORequest req, int page, int size,
         boolean unboundedFetch, boolean forceFullDetails) {

    // ── Approver pre-filter ────────────────────────────────────────────────
    // The pending approver can come from the logged-in user (pendingApprovers), the
    // filter dialog (filterBy) or the grid's column filter (columnName/searchQuery).
    // All of them are resolved here, BEFORE paging: filtering an already-fetched page
    // in memory only kept that page's matches and left totalRecords unfiltered.
    Set<Long> allowedIds = null;
    long approverFilteredTotal = -1L;
    String columnName = req.getColumnName();
    String searchQuery = req.getSearchQuery();

    List<String> approverNames = new ArrayList<>();
    if (hasValue(req.getPendingApprovers())) {
        approverNames.add(req.getPendingApprovers().trim());
    }
    if (req.getFilterBy() != null) {
        for (DccPORequest.FilterCriteria f : req.getFilterBy()) {
            if (isPendingApproverColumn(f.getColumn()) && hasValue(f.getValue())) {
                approverNames.add(f.getValue().trim());
            }
        }
    }
    if (isPendingApproverColumn(columnName) && hasValue(searchQuery)) {
        approverNames.add(searchQuery.trim());
        columnName = null;   // not a DCC column; DccSpecification would ignore it anyway
        searchQuery = null;
    }

    for (String approverName : approverNames) {
        List<Long> matched = approvalsRepository.findDccIdsByPendingApproverName(approverName);
        if (allowedIds == null) {
            allowedIds = new HashSet<>(matched);
        } else {
            allowedIds.retainAll(matched);   // several approver filters must all hold
        }
        if (allowedIds.isEmpty()) {
            logger.info("No DCCs for pending approver(s) {}", approverNames);
            return FetchContext.empty();
        }
    }
    if (allowedIds != null) {
        approverFilteredTotal = allowedIds.size();
        logger.info("Approver pre-filter {} matched {} DCC IDs", approverNames, allowedIds.size());
    }

    // ── Build filterMap ────────────────────────────────────────────────────
    Map<String, String> filterMap = new HashMap<>();
    if (req.getFilterBy() != null) {
        for (DccPORequest.FilterCriteria f : req.getFilterBy()) {
            if (f.getColumn() != null && f.getValue() != null && !f.getValue().trim().isEmpty()
                    && !isHiddenColumn(req, f.getColumn())) {
                filterMap.put(f.getColumn(), f.getValue());
            }
        }
    }
    if (isHiddenColumn(req, columnName)) {
        columnName = null;   // nobody filters on a column they can't see
        searchQuery = null;
    }

    // ── Build spec ────────────────────────────────────────────────────────
    // Pass allowedIds always — DccSpecification must add "record_no IN (...)"
    // when allowedIds is non-null and non-empty.
    DccSpecification spec = new DccSpecification(
            req.getSupplierId(),
            null,                      // pendingApprovers handled above
            columnName,
            searchQuery,
            req.getOperator(),
            allowedIds,                // null == no restriction; non-null == hard IN filter
            filterMap,
            req.getCreatedDateStart(),
            req.getCreatedDateEnd());

    // ── Fetch DCCs ────────────────────────────────────────────────────────
    Page<DCC> dccPage;
    if (unboundedFetch) {
        List<DCC> all = tbDccRepository.findAll(spec, Sort.by(Sort.Direction.DESC, "recordNo"));
        dccPage = new org.springframework.data.domain.PageImpl<>(all);
    } else {
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "recordNo"));
        dccPage = tbDccRepository.findAll(spec, pageable);
    }

    List<DCC> dccList = dccPage.getContent();
    // Always the DB count: allowedIds.size() over-counts when other filters (PO number,
    // status, ...) are combined with the approver filter.
    long totalFiltered = unboundedFetch ? dccList.size() : dccPage.getTotalElements();

    logger.info("DB returned {} DCC records (totalFiltered={})", dccList.size(), totalFiltered);

    if (dccList.isEmpty()) return FetchContext.empty();
    validatePoNumbers(dccList);

    boolean fetchParentOnly = !forceFullDetails
            && !(hasValue(req.getColumnName())
                    && req.getColumnName().equalsIgnoreCase("recordNo")
                    && hasValue(req.getSearchQuery()));

    List<Long>   dccIds    = dccList.stream().map(DCC::getRecordNo).collect(Collectors.toList());
    List<String> poNumbers = dccList.stream().map(DCC::getPoNumber).distinct().collect(Collectors.toList());

    Map<String, List<tbPurchaseOrder>>            poMap      = batchLoadPurchaseOrders(poNumbers);
    Map<Long,   TbCategoryApprovalRequests>       latestReqs = batchLoadLatestApprovalRequests(dccIds);
    Map<Long,   List<TbCategoryApprovalRequests>> allReqs    = batchLoadAllRequestsByDcc(dccIds);
    Map<Long,   List<TbCategoryApprovals>>        approvMap  = batchLoadApprovals(allReqs);

    Map<String, List<tb_PurchaseOrderUPL>> uplMap      = null;
    Map<Long,   List<DCCLineItem>>         lnMap       = null;
    Map<String, tb_Site>                   siteBySiteId = null;
    QuantityContext                         qtyCtx      = null;

    if (!fetchParentOnly) {
        uplMap       = batchLoadUplMap(poNumbers);
        lnMap        = batchLoadDccLineItems(dccIds);
        siteBySiteId = DccSiteRegionResolver.loadSiteBySiteIdMap(lnMap, tbSiteRepo);
        qtyCtx       = buildQuantityContext(poNumbers, dccList, uplMap, lnMap, poMap);
    }

    return new FetchContext(dccList, totalFiltered, approverFilteredTotal, fetchParentOnly,
            poMap, latestReqs, allReqs, approvMap, uplMap, lnMap, siteBySiteId, qtyCtx);
}

    // ─── QUANTITY CONTEXT (eliminates N+1) ────────────────────────────────────

    /**
     * Pre-loads and pre-computes all data needed by {@link #calculateQuantities}.
     * Previously that method issued 4 DB queries per line item per UPL; now it's zero.
     *
     * Keys use the pattern "poNumber|poLineNumber|uplLine" or "poNumber|poLineNumber".
     */
    private QuantityContext buildQuantityContext(
            List<String> poNumbers,
            List<DCC> dccList,
            Map<String, List<tb_PurchaseOrderUPL>> uplMap,
            Map<Long,   List<DCCLineItem>>          lnMap,
            Map<String, List<tbPurchaseOrder>>      poMap) {

        // ── 1. Index DCC status by recordNo for O(1) lookup ───────────────────
        // (dccList already contains all DCCs for this page/export)
        Map<Long, String> dccStatusByRecordNo = dccList.stream()
                .collect(Collectors.toMap(DCC::getRecordNo, DCC::getStatus, (a, b) -> a));

        // ── 2. Load ALL line items for the PO numbers in bulk ─────────────────
        // We need items beyond just the current page's DCCs because the delivered-qty
        // sum includes items from OTHER DCCs sharing the same PO/line/upl.
        List<DCCLineItem> allLnForPos = tbDccLnRepository.findByPoIdIn(poNumbers);

        // ── 3. Load ALL DCC statuses for those extra dccIds (not on current page) ──
        Set<Long> extraDccIds = allLnForPos.stream()
                .map(ln -> {
                    try { return Long.parseLong(ln.getDccId()); }
                    catch (NumberFormatException e) { return -1L; }
                })
                .filter(id -> id > 0 && !dccStatusByRecordNo.containsKey(id))
                .collect(Collectors.toSet());

        if (!extraDccIds.isEmpty()) {
            tbDccRepository.findByRecordNoIn(new ArrayList<>(extraDccIds))
                    .forEach(d -> dccStatusByRecordNo.put(d.getRecordNo(), d.getStatus()));
        }

        // ── 4. Build delivered-qty map: "poNumber|poLineNumber|uplLine" → sum ─
        // Mirrors the filter in the old calculateQuantities:
        //   status NOT IN ('incomplete','rejected') AND uplLineNumber present
        Set<String> excludedStatuses = new HashSet<>(Arrays.asList("incomplete", "rejected"));

        Map<String, Double> deliveredByUplKey = new HashMap<>();
        for (DCCLineItem ln : allLnForPos) {
            if (!hasValue(ln.getUplLineNumber())) continue;
            if (ln.getDeliveredQty() == null) continue;
            long dccId;
            try { dccId = Long.parseLong(ln.getDccId()); } catch (NumberFormatException e) { continue; }
            String status = dccStatusByRecordNo.get(dccId);
            if (status != null && excludedStatuses.contains(status.toLowerCase())) continue;
            String key = ln.getPoId() + "|" + ln.getLineNumber() + "|" + ln.getUplLineNumber();
            deliveredByUplKey.merge(key, ln.getDeliveredQty(), Double::sum);
        }

        // ── 5. Build exists map: "poNumber|poLineNumber|uplLine" → boolean ────
        Map<String, Boolean> dccLnExistsByKey = new HashMap<>();
        for (DCCLineItem ln : allLnForPos) {
            if (!hasValue(ln.getPoId()) || !hasValue(ln.getLineNumber())) continue;
            String key = ln.getPoId() + "|" + ln.getLineNumber() + "|"
                    + (hasValue(ln.getUplLineNumber()) ? ln.getUplLineNumber() : "");
            dccLnExistsByKey.put(key, true);
        }

        // ── 6. Build UPL-by-PO-line map: "poNumber|poLineNumber" → List<UPL> ─
        Map<String, List<tb_PurchaseOrderUPL>> uplByPoLine = new HashMap<>();
        for (List<tb_PurchaseOrderUPL> upls : uplMap.values()) {
            for (tb_PurchaseOrderUPL upl : upls) {
                if (!hasValue(upl.getPoNumber()) || !hasValue(upl.getPoLineNumber())) continue;
                String key = upl.getPoNumber() + "|" + upl.getPoLineNumber();
                uplByPoLine.computeIfAbsent(key, k -> new ArrayList<>()).add(upl);
            }
        }

        // ── 7. Non-UPL PO Pending Qty: "poNumber|poLineNumber" → pending ─────
        // Same formula combinedPurchaseOrderView uses for poPendingQuantity on a PO line with no
        // ACTIVE UPL (what the create-acceptance-request page validates against):
        //   quantityDue (quantityDueNew if poQtyNew > 0, else quantityDueOld)
        //   - sum of deliveredQty on that PO + line, excluding incomplete/rejected/returned DCCs.
        // UPL rows keep their own calculation in calculateQuantitiesFromContext.
        Set<String> excludedForPending = new HashSet<>(Arrays.asList("incomplete", "rejected", "returned"));
        Map<String, Double> deliveredByPoLine = new HashMap<>();
        for (DCCLineItem ln : allLnForPos) {
            if (!hasValue(ln.getPoId()) || !hasValue(ln.getLineNumber()) || ln.getDeliveredQty() == null) continue;
            long dccId;
            try { dccId = Long.parseLong(ln.getDccId()); } catch (NumberFormatException e) { continue; }
            String status = dccStatusByRecordNo.get(dccId);
            // A NULL status never satisfies the view's NOT IN, so it isn't counted there either.
            if (status == null || excludedForPending.contains(status.toLowerCase())) continue;
            deliveredByPoLine.merge(ln.getPoId() + "|" + ln.getLineNumber(), ln.getDeliveredQty(), Double::sum);
        }
        Map<String, Double> nonUplPendingByPoLine = new HashMap<>();
        if (poMap != null) {
            for (List<tbPurchaseOrder> lines : poMap.values()) {
                for (tbPurchaseOrder po : lines) {
                    if (!hasValue(po.getPoNumber()) || po.getLineNumber() == null) continue;
                    String key = po.getPoNumber() + "|" + po.getLineNumber();
                    nonUplPendingByPoLine.putIfAbsent(key,
                            quantityDue(po) - deliveredByPoLine.getOrDefault(key, 0.0));
                }
            }
        }

        logger.info("QuantityContext built: {} deliveredKeys, {} uplByPoLineKeys, {} existsKeys, {} nonUplPendingKeys",
                deliveredByUplKey.size(), uplByPoLine.size(), dccLnExistsByKey.size(), nonUplPendingByPoLine.size());

        return new QuantityContext(deliveredByUplKey, uplByPoLine, dccLnExistsByKey, nonUplPendingByPoLine);
    }

    /** quantityDueNew when the PO line was re-quantified (poQtyNew > 0), else quantityDueOld. */
    private static double quantityDue(tbPurchaseOrder po) {
        Double qtyNew = po.getPoQtyNew();
        Double due = (qtyNew != null && qtyNew > 0) ? po.getQuantityDueNew() : po.getQuantityDueOld();
        return due != null ? due : 0.0;
    }

    private List<DccPOCombinedViewDTO> fetchRows(FetchContext ctx) {
        if (ctx.isEmpty) return List.of();
        SimpleDateFormat fmt = new SimpleDateFormat(DATE_FMT);
        return ctx.fetchParentOnly ? buildParentOnlyRows(ctx, fmt) : buildFullRows(ctx, fmt);
    }

    // ─── IN-MEMORY FILTERS ────────────────────────────────────────────────────

 private List<DccPOCombinedViewDTO> applyInMemoryFilters(
        List<DccPOCombinedViewDTO> rows, DccPORequest req) {

    SimpleDateFormat sdf = new SimpleDateFormat(DATE_FMT, Locale.ENGLISH);

    // NOTE: pendingApprovers is now handled at the DB level via allowedIds in
    // DccSpecification — do NOT filter it again here, or valid rows get dropped.

    if (req.getFilterBy() != null) {
        for (DccPORequest.FilterCriteria fc : req.getFilterBy()) {
            if (fc.getColumn() == null || !hasValue(fc.getValue())) continue;
            String col = fc.getColumn().toLowerCase();
            String val = fc.getValue().trim();
            String op  = fc.getOperator();

            switch (col) {
                // pendingApprovers filterBy entries are applied before paging in
                // buildFetchContext (allowedIds), so they're not repeated here.
                case "approvalcount":
                    try {
                        Long expected = Long.parseLong(val);
                        rows = rows.stream()
                                .filter(dto -> expected.equals(dto.getApprovalCount()))
                                .collect(Collectors.toList());
                    } catch (NumberFormatException ignored) {}
                    break;
                case "supplierid":
                    rows = rows.stream()
                            .filter(dto -> dto.getSupplierId() != null
                                    && applyOp(dto.getSupplierId(), val, op))
                            .collect(Collectors.toList());
                    break;
                case "dateapproved":
                    rows = rows.stream()
                            .filter(dto -> dto.getDateApproved() != null
                                    && applyOp(dto.getDateApproved(), val, op))
                            .collect(Collectors.toList());
                    break;
                default:
                    break;
            }
        }
    }

    String aStart = req.getApprovedDateStart();
    String aEnd   = req.getApprovedDateEnd();
    if (hasValue(aStart) || hasValue(aEnd)) {
        rows = rows.stream().filter(dto -> {
            try {
                if (!hasValue(dto.getDateApproved())) return false;
                Date d = sdf.parse(dto.getDateApproved());
                if (hasValue(aStart) && d.before(sdf.parse(aStart))) return false;
                if (hasValue(aEnd)   && d.after(sdf.parse(aEnd)))    return false;
                return true;
            } catch (ParseException e) { return true; }
        }).collect(Collectors.toList());
    }

    return rows;
}
    private boolean applyOp(String fieldValue, String query, String op) {
        if (fieldValue == null || query == null) return false;
        String fv = fieldValue.toLowerCase();
        String q  = query.toLowerCase();
        String normalizedOp = op != null ? op.toUpperCase() : "CONTAINS";
        switch (normalizedOp) {
            case "EQUALS":
            case "EQ":          return fv.equals(q);
            case "STARTS_WITH":
            case "STARTSWITH":  return fv.startsWith(q);
            case "ENDS_WITH":
            case "ENDSWITH":    return fv.endsWith(q);
            default:            return fv.contains(q);
        }
    }

    // ─── ROW BUILDERS ─────────────────────────────────────────────────────────

 private List<DccPOCombinedViewDTO> buildParentOnlyRows(FetchContext ctx, SimpleDateFormat fmt) {
    List<DccPOCombinedViewDTO> result = new ArrayList<>(ctx.dccList.size());
    for (DCC dcc : ctx.dccList) {
        List<tbPurchaseOrder> pos = ctx.poMap.getOrDefault(dcc.getPoNumber(), List.of());
        if (pos.isEmpty()) {
            // Matches original service behaviour: log and skip, don't throw
            logger.error("No Purchase Order found for poNumber: {} in DCC record: {}. Skipping.",
                    dcc.getPoNumber(), dcc.getRecordNo());
            continue;
        }

        TbCategoryApprovalRequests latestReq = ctx.latestReqs.get(dcc.getRecordNo());
        DccPOCombinedViewDTO dto = new DccPOCombinedViewDTO();
        populateDccFields(dto, dcc, fmt, latestReq);
        populatePoFields(dto, pos.get(0));

        if (latestReq != null) {
            List<TbCategoryApprovalRequests> all = ctx.allReqs.getOrDefault(dcc.getRecordNo(), List.of());
            calculateApprovalFieldsBatched(dto, latestReq, all, collectApprovals(all, ctx.approvMap));
        } else {
            setDefaultApprovalFields(dto);
        }
        result.add(dto);
    }
    return result;
}
    private List<DccPOCombinedViewDTO> buildFullRows(FetchContext ctx, SimpleDateFormat fmt) {

        List<DccPOCombinedViewDTO> result = new ArrayList<>();
        Set<Long> processed = new HashSet<>();

        for (DCC dcc : ctx.dccList) {
            if (processed.contains(dcc.getRecordNo())) continue;

            List<tbPurchaseOrder> pos = ctx.poMap.getOrDefault(dcc.getPoNumber(), List.of());
            if (pos.isEmpty()) throw new DccPOProcessingException(
                    "Missing PO for DCC record: " + dcc.getRecordNo());

            List<tb_PurchaseOrderUPL> uplList = ctx.uplMap != null
                    ? ctx.uplMap.getOrDefault(dcc.getPoNumber(), List.of())
                    : List.of();
            List<DCCLineItem> lnList = ctx.lnMap != null
                    ? ctx.lnMap.getOrDefault(dcc.getRecordNo(), List.of())
                    : List.of();

            // Line items are required; UPL is optional (UPL-derived fields stay null/blank).
            if (lnList.isEmpty()) {
                processed.add(dcc.getRecordNo());
                continue;
            }

            TbCategoryApprovalRequests latestReq = ctx.latestReqs.get(dcc.getRecordNo());
            List<TbCategoryApprovalRequests> allR = ctx.allReqs.getOrDefault(dcc.getRecordNo(), List.of());
            List<TbCategoryApprovals> allA = collectApprovals(allR, ctx.approvMap);

            result.addAll(buildLineRows(dcc, pos, uplList, lnList,
                    latestReq, allR, allA, fmt, ctx.qtyCtx, ctx.siteBySiteId));
            processed.add(dcc.getRecordNo());
        }
        return result;
    }

    private List<DccPOCombinedViewDTO> buildLineRows(
            DCC dcc, List<tbPurchaseOrder> pos,
            List<tb_PurchaseOrderUPL> uplList, List<DCCLineItem> lnList,
            TbCategoryApprovalRequests latestReq,
            List<TbCategoryApprovalRequests> allReqs, List<TbCategoryApprovals> allApprovals,
            SimpleDateFormat fmt, QuantityContext qtyCtx, Map<String, tb_Site> siteBySiteId) {

        List<DccPOCombinedViewDTO> dtos = new ArrayList<>();

        // Each line item must use its own PO line - non-UPL rows take itemPartNumber,
        // poLineDescription and quantities from it. tbPurchaseOrder.lineNumber is an Integer
        // while DCCLineItem.lineNumber is a String, so key by the string form.
        Map<String, tbPurchaseOrder> poByLine = new HashMap<>();
        for (tbPurchaseOrder p : pos) {
            if (p.getLineNumber() != null)
                poByLine.putIfAbsent(String.valueOf(p.getLineNumber()), p);
        }

        for (DCCLineItem ln : lnList) {
            tbPurchaseOrder po = hasValue(ln.getLineNumber())
                    ? poByLine.getOrDefault(ln.getLineNumber().trim(), pos.get(0))
                    : pos.get(0);

            List<tb_PurchaseOrderUPL> matchedUpls = new ArrayList<>();
            if (uplList != null) {
                for (tb_PurchaseOrderUPL upl : uplList) {
                    boolean matches = hasValue(ln.getUplLineNumber())
                            ? (ln.getUplLineNumber().equals(upl.getUplLine())
                               && upl.getPoLineNumber().equals(ln.getLineNumber())
                               && upl.getPoNumber().equals(dcc.getPoNumber()))
                            : (po.getLineNumber().equals(ln.getLineNumber())
                               && po.getPoNumber().equals(dcc.getPoNumber()));
                    if (matches) matchedUpls.add(upl);
                }
            }

            // No UPL match → still emit the line with PO + LN data; UPL fields remain null/blank.
            if (matchedUpls.isEmpty()) {
                dtos.add(buildSingleLineRow(dcc, po, ln, null, latestReq, allReqs, allApprovals,
                        fmt, qtyCtx, siteBySiteId));
                continue;
            }

            for (tb_PurchaseOrderUPL upl : matchedUpls) {
                dtos.add(buildSingleLineRow(dcc, po, ln, upl, latestReq, allReqs, allApprovals,
                        fmt, qtyCtx, siteBySiteId));
            }
        }
        return dtos;
    }

    private DccPOCombinedViewDTO buildSingleLineRow(
            DCC dcc, tbPurchaseOrder po, DCCLineItem ln, tb_PurchaseOrderUPL upl,
            TbCategoryApprovalRequests latestReq,
            List<TbCategoryApprovalRequests> allReqs, List<TbCategoryApprovals> allApprovals,
            SimpleDateFormat fmt, QuantityContext qtyCtx, Map<String, tb_Site> siteBySiteId) {

        DccPOCombinedViewDTO dto = new DccPOCombinedViewDTO();
        populateDccFields(dto, dcc, fmt, latestReq);
        populateLineItemFields(dto, ln, siteBySiteId, fmt);
        populatePoAndUplFields(dto, ln, po, upl);
        calculateQuantitiesFromContext(dto, dcc, ln, upl, qtyCtx);

        if (latestReq != null) {
            calculateApprovalFieldsBatched(dto, latestReq, allReqs, allApprovals);
        } else {
            setDefaultApprovalFields(dto);
        }
        return dto;
    }

    // ─── ZAIN-ONLY COLUMNS ─────────────────────────────────────────────────────

    /** Vendor pages send their own supplierId; Zain users send "0". */
    static boolean isVendorRequest(DccPORequest req) {
        String supplierId = req.getSupplierId();
        return supplierId != null && !supplierId.isBlank() && !"0".equals(supplierId.trim());
    }

    /**
     * The invoice number is hidden unless the viewer (viewerUserId) is an AMU user or an admin. Checked once per
     * request.
     */
    boolean invoiceHidden(DccPORequest req) {
        if (req.invoiceHiddenCache() == null) {
            req.cacheInvoiceHidden(isVendorRequest(req) || !invoiceVisibility.canSeeInvoice(req.getViewerUserId()));
        }
        return req.invoiceHiddenCache();
    }

    /** A Zain-only column for a vendor, or the invoice number for a user who can't see it. */
    boolean isHiddenColumn(DccPORequest req, String column) {
        if (column == null) {
            return false;
        }
        if (isVendorRequest(req) && isZainOnlyColumn(column)) {
            return true;
        }
        return "invoicenumber".equalsIgnoreCase(column.trim()) && invoiceHidden(req);
    }

    /** Columns vendors don't see (awaiting-invoice journey): Received and the invoice number. */
    static boolean isZainOnlyColumn(String column) {
        return column != null && ("isreceived".equalsIgnoreCase(column.trim()) || "invoicenumber".equalsIgnoreCase(column.trim()));
    }

    // ─── RESPONSE GROUPING ────────────────────────────────────────────────────

    private List<DccPOParentDTO> groupIntoParents(List<DccPOCombinedViewDTO> rows, boolean parentOnly) {
        Map<Long, List<DccPOCombinedViewDTO>> grouped = new LinkedHashMap<>();
        for (DccPOCombinedViewDTO r : rows)
            grouped.computeIfAbsent(r.getDccRecordNo(), k -> new ArrayList<>()).add(r);

        return grouped.entrySet().stream().map(entry -> {
            DccPOCombinedViewDTO first = entry.getValue().get(0);
            DccPOParentDTO p = new DccPOParentDTO();
            p.setRecordNo(first.getDccRecordNo());
            p.setDccPoNumber(first.getDccPoNumber());
            p.setNewProjectName(first.getNewProjectName());
            p.setDccAcceptanceType(first.getDccAcceptanceType());
            p.setDccStatus(first.getDccStatus());
            p.setIsReceived(first.getIsReceived());
            p.setInvoiceNumber(first.getInvoiceNumber());
            p.setDccCreatedDate(first.getDccCreatedDate());
            p.setDateApproved(first.getDateApproved());
            p.setVendorComment(first.getVendorComment());
            p.setDccId(first.getDccId());
            p.setPoId(first.getPoId());
            p.setProjectName(first.getProjectName());
            p.setSupplierId(first.getSupplierId());
            p.setVendorNumber(first.getVendorNumber());
            p.setVendorName(first.getVendorName());
            p.setCreatedBy(first.getCreatedBy());
            p.setCreatedByName(first.getCreatedByName());
            p.setApprovalCount(first.getApprovalCount());
            p.setPendingApprovers(first.getPendingApprovers());
            p.setApproverComment(first.getApproverComment());
            p.setUserAging(first.getUserAging());
            p.setTotalAging(first.getTotalAging());
            p.setVendorEmail(first.getDccVendorEmail());
            p.setDccCurrency(first.getDccCurrency());

            List<DccPOLineItemDTO> lineItems = new ArrayList<>();
            if (!parentOnly && first.getLnRecordNo() != null) {
                lineItems = entry.getValue().stream()
                        .map(this::toLineItemDto).collect(Collectors.toList());
            }
            p.setLineItems(lineItems);
            return p;
        }).collect(Collectors.toList());
    }

    private DccPOLineItemDTO toLineItemDto(DccPOCombinedViewDTO dto) {
        DccPOLineItemDTO li = new DccPOLineItemDTO();
        li.setRecordNo(dto.getLnRecordNo());
        li.setLnProductName(dto.getLnProductName());
        li.setSerialNumber(dto.getLnProductSerialNo());
        li.setDeliveredQty(dto.getLnDeliveredQty());
        li.setLocationName(dto.getLnLocationName());
        li.setRegion(dto.getRegion());
        li.setDateInService(dto.getLnInserviceDate());
        li.setLnUnitPrice(dto.getLnUnitPrice());
        li.setScopeOfWork(dto.getLnScopeOfWork());
        li.setRemarks(dto.getLnRemarks());
        li.setItemCode(dto.getUplLineItemCode());
        li.setLinkId(dto.getLinkId() != null ? String.valueOf(dto.getLinkId()) : "");
        li.setTagNumber(dto.getTagNumber());
        li.setPoLineNumber(dto.getLineNumber());
        li.setActualItemCode(dto.getActualItemCode());
        li.setUplLineNumber(dto.getUplLineNumber());
        li.setCurrency(dto.getDccCurrency());
        li.setPoId(dto.getPoId());
        li.setUPLACPTRequestValue(dto.getUPLACPTRequestValue());
        li.setpoAcceptanceQty(dto.getpoAcceptanceQty());
        li.setPOLineAcceptanceQty(dto.getPOLineAcceptanceQty());
        li.setPoPendingQuantity(dto.getPoPendingQuantity());
        li.setPoOrderQuantity(dto.getPoOrderQuantity());
        li.setItemPartNumber(dto.getItemPartNumber());
        li.setPoLineDescription(dto.getPoLineDescription());
        li.setUplLineQuantity(dto.getUplLineQuantity());
        li.setPoLineQuantity(dto.getPoLineQuantity());
        li.setUplLineItemCode(dto.getUplLineItemCode());
        li.setUplLineDescription(dto.getUplLineDescription());
        li.setUom(dto.getUnitOfMeasure());
        li.setActiveOrPassive(dto.getActiveOrPassive());
        li.setUplPendingQuantity(dto.getUplPendingQuantity());
        return li;
    }

    // ─── BATCH LOADERS ────────────────────────────────────────────────────────

    private Map<String, List<tbPurchaseOrder>> batchLoadPurchaseOrders(List<String> poNums) {
        return tbPurchaseOrderRepository.findByPoNumberIn(poNums)
                .stream().collect(Collectors.groupingBy(tbPurchaseOrder::getPoNumber));
    }

    private Map<String, List<tb_PurchaseOrderUPL>> batchLoadUplMap(List<String> poNums) {
        // Only ACTIVE revisions - a UPL line can have a DELETED row alongside its ACTIVE
        // one sharing the same (poNumber, poLineNumber, uplLine) key, and buildLineRows()
        // matches every DCC line item against every UPL row with that key, so an
        // unfiltered fetch here duplicates every matching line item once per extra revision.
        return tbPurchaseOrderUplRepository.findByPoNumberIn(poNums)
                .stream()
                .filter(u -> "ACTIVE".equalsIgnoreCase(u.getStatus()))
                .collect(Collectors.groupingBy(tb_PurchaseOrderUPL::getPoNumber));
    }

    private Map<Long, List<DCCLineItem>> batchLoadDccLineItems(List<Long> ids) {
        return tbDccLnRepository.findByDccIdIn(
                ids.stream().map(String::valueOf).collect(Collectors.toList()))
                .stream().collect(Collectors.groupingBy(ln -> Long.parseLong(ln.getDccId())));
    }

    private Map<Long, TbCategoryApprovalRequests> batchLoadLatestApprovalRequests(List<Long> ids) {
        Map<Long, TbCategoryApprovalRequests> latest = new LinkedHashMap<>();
        for (TbCategoryApprovalRequests r :
                approvalRequestsRepository.findByAcceptanceRequestRecordNoInOrderByRecordDateTimeDesc(ids))
            latest.putIfAbsent(r.getAcceptanceRequestRecordNo(), r);
        return latest;
    }

    private Map<Long, List<TbCategoryApprovalRequests>> batchLoadAllRequestsByDcc(List<Long> ids) {
        return approvalRequestsRepository
                .findByAcceptanceRequestRecordNoInOrderByRecordDateTimeDesc(ids)
                .stream()
                .collect(Collectors.groupingBy(TbCategoryApprovalRequests::getAcceptanceRequestRecordNo));
    }

    private Map<Long, List<TbCategoryApprovals>> batchLoadApprovals(
            Map<Long, List<TbCategoryApprovalRequests>> byDcc) {
        List<Long> ids = byDcc.values().stream().flatMap(List::stream)
                .map(TbCategoryApprovalRequests::getRecordNo).distinct().collect(Collectors.toList());
        if (ids.isEmpty()) return Map.of();
        return approvalsRepository.findByApprovalRecordIdIn(ids)
                .stream().collect(Collectors.groupingBy(TbCategoryApprovals::getApprovalRecordId));
    }

    private List<TbCategoryApprovals> collectApprovals(List<TbCategoryApprovalRequests> reqs,
                                                        Map<Long, List<TbCategoryApprovals>> map) {
        return reqs.stream().map(TbCategoryApprovalRequests::getRecordNo)
                .flatMap(id -> map.getOrDefault(id, List.of()).stream())
                .collect(Collectors.toList());
    }

    // ─── DTO POPULATORS ───────────────────────────────────────────────────────

    private void populateDccFields(DccPOCombinedViewDTO dto, DCC dcc,
                                   SimpleDateFormat fmt, TbCategoryApprovalRequests latestReq) {
        dto.setDccRecordNo(dcc.getRecordNo());
        dto.setDccPoNumber(dcc.getPoNumber());
        dto.setDccVendorName(dcc.getVendorName());
        dto.setDccVendorEmail(dcc.getVendorEmail());
        dto.setDccProjectName(dcc.getProjectName());
        dto.setDccAcceptanceType(dcc.getAcceptanceType());
        dto.setDccStatus(dcc.getStatus());
        dto.setIsReceived(dcc.getIsReceived());
        dto.setInvoiceNumber(dcc.getInvoiceNumber());
        dto.setDccCreatedDate(dcc.getCreatedDate() != null ? fmt.format(dcc.getCreatedDate()) : null);
        dto.setVendorComment(dcc.getVendorComment());
        dto.setDccId(dcc.getDccId());
        dto.setDccCurrency(dcc.getCurrency());
        dto.setCreatedBy(dcc.getCreatedBy());
        dto.setCreatedByName(dcc.getCreatedBy());
        if (latestReq != null && latestReq.getApprovedDate() != null) {
            dto.setDateApproved(fmt.format(Date.from(
                    latestReq.getApprovedDate().atZone(ZoneId.of("Africa/Nairobi")).toInstant())));
        }
    }

    private void populatePoFields(DccPOCombinedViewDTO dto, tbPurchaseOrder po) {
        dto.setPoId(po.getPoNumber());
        dto.setProjectName(resolveProjectName(po));
        dto.setNewProjectName(po.getNewProjectName());
        dto.setSupplierId(po.getVendorNumber());
        dto.setVendorNumber(po.getVendorNumber());
        dto.setVendorName(po.getVendorName());
    }

    private void populateLineItemFields(DccPOCombinedViewDTO dto, DCCLineItem ln,
                                        Map<String, tb_Site> siteBySiteId, SimpleDateFormat fmt) {
        dto.setLnRecordNo(ln.getRecordNo());
        dto.setLnProductName(ln.getProductName());
        dto.setLnProductSerialNo(ln.getSerialNumber());
        dto.setLnDeliveredQty(ln.getDeliveredQty());
        dto.setLnLocationName(ln.getLocationName());
        dto.setRegion(DccSiteRegionResolver.resolveRegion(siteBySiteId, ln.getLocationName(), tbSiteRepo));
        dto.setLnInserviceDate(ln.getDateInService() != null ? fmt.format(ln.getDateInService()) : null);
        dto.setLnUnitPrice(ln.getUnitPrice() != null ? ln.getUnitPrice() : 0.0);
        dto.setLnScopeOfWork(ln.getScopeOfWork());
        dto.setLnRemarks(ln.getRemarks());
        dto.setLinkId(ln.getLinkId());
        dto.setTagNumber(ln.getTagNumber());
        dto.setLineNumber(ln.getLineNumber());
        dto.setActualItemCode(ln.getActualItemCode());
        dto.setUplLineNumber(ln.getUplLineNumber());
        dto.setpoAcceptanceQty(ln.getpoAcceptanceQty());
    }

    private void populatePoAndUplFields(DccPOCombinedViewDTO dto, DCCLineItem ln,
                                        tbPurchaseOrder po, tb_PurchaseOrderUPL upl) {
        dto.setPoId(po.getPoNumber());
        dto.setProjectName(resolveProjectName(po));
        dto.setNewProjectName(po.getNewProjectName());
        dto.setSupplierId(po.getVendorNumber());
        dto.setVendorNumber(po.getVendorNumber());
        dto.setVendorName(po.getVendorName());

        if (upl == null) {
            // No UPL row (non-UPL PO line): fall back to the PO's own item code/description,
            // matching the same fallback already used by dccPOCombinedView's SQL for the edit
            // flow. There's no PO-side equivalent for UOM (tb_PurchaseOrder has no such column),
            // so unitOfMeasure intentionally stays blank here.
            dto.setPoLineQuantity(parsePoQty(po));
            dto.setPoOrderQuantity(parsePoQty(po));
            dto.setItemPartNumber(po.getItemPartNumber());
            dto.setPoLineDescription(po.getPoLineDescription());
            return;
        }

        double orderQty = hasValue(ln.getUplLineNumber()) ? upl.getPoLineQuantity() : parsePoQty(po);
        dto.setPoLineQuantity(orderQty);
        dto.setPoOrderQuantity(orderQty);
        dto.setPoLineDescription(upl.getPoLineDescription());
        dto.setUplLineQuantity(upl.getUplLineQuantity());
        dto.setUplLineItemCode(upl.getUplLineItemCode());
        dto.setUplLineDescription(upl.getUplLineDescription());
        dto.setUnitOfMeasure(upl.getUom());
        dto.setActiveOrPassive(upl.getActiveOrPassive());
        dto.setItemCode(upl.getUplLineItemCode());
        dto.setItemPartNumber(upl.getPoLineItemCode());
    }

    /**
     * Replaces the old {@code calculateQuantities} method.
     * Zero DB queries — reads everything from the pre-built {@link QuantityContext}.
     * When {@code upl} is null (non-UPL row), UPL-derived quantity fields are left null/blank and
     * PO Pending Qty comes from the non-UPL formula in {@link QuantityContext#nonUplPendingByPoLine}.
     */
    private void calculateQuantitiesFromContext(DccPOCombinedViewDTO dto, DCC dcc, DCCLineItem ln,
                                                tb_PurchaseOrderUPL upl,
                                                QuantityContext qtyCtx) {
        if (upl == null || qtyCtx == null) {
            dto.setUPLACPTRequestValue(null);
            dto.setPOLineAcceptanceQty(null);
            dto.setPoPendingQuantity(upl == null && qtyCtx != null
                    ? qtyCtx.nonUplPendingByPoLine.get(dcc.getPoNumber() + "|" + ln.getLineNumber())
                    : null);
            dto.setUplPendingQuantity(null);
            return;
        }

        // ── totalDelivered (was: N queries per row) ───────────────────────────
        double totalDelivered = 0.0;
        if (hasValue(upl.getUplLine())) {
            String key = upl.getPoNumber() + "|" + upl.getPoLineNumber() + "|" + upl.getUplLine();
            totalDelivered = qtyCtx.deliveredByUplKey.getOrDefault(key, 0.0);
        }
        dto.setUPLACPTRequestValue(totalDelivered);

        // ── poLineAccQty (was: 1 query per row returning a list) ──────────────
        String poLineKey = upl.getPoNumber() + "|" + upl.getPoLineNumber();
        List<tb_PurchaseOrderUPL> siblingUpls =
                qtyCtx.uplByPoLine.getOrDefault(poLineKey, List.of());

        double poLineAccQty = siblingUpls.stream()
                .filter(u -> u.getUplLineQuantity() != null && u.getUplLineQuantity() > 0
                        && u.getPoLineQuantity() != null && u.getPoLineUnitPrice() != null)
                .mapToDouble(u -> {
                    double denom = u.getPoLineQuantity() * u.getPoLineUnitPrice();
                    return denom == 0 ? 0.0 : (u.getUplLineQuantity() * u.getPoLineQuantity()) / denom;
                }).sum();
        dto.setPOLineAcceptanceQty(poLineAccQty);

        // ── exists check (was: 1 exists query per row) ────────────────────────
        String existsKey = upl.getPoNumber() + "|" + upl.getPoLineNumber() + "|"
                + (hasValue(upl.getUplLine()) ? upl.getUplLine() : "");
        boolean exists = qtyCtx.dccLnExistsByKey.getOrDefault(existsKey, false);

        dto.setPoPendingQuantity(exists ? poLineAccQty
                : (upl.getPoLineQuantity() != null ? upl.getPoLineQuantity() : 0.0));
        dto.setUplPendingQuantity(Math.max(
                upl.getUplLineQuantity() != null ? upl.getUplLineQuantity() - totalDelivered : 0.0, 0.0));
    }

    // ─── APPROVAL FIELDS ──────────────────────────────────────────────────────

    private void calculateApprovalFieldsBatched(DccPOCombinedViewDTO dto,
            TbCategoryApprovalRequests latestReq,
            List<TbCategoryApprovalRequests> allReqs,
            List<TbCategoryApprovals> allApprovals) {

        LocalDateTime now = LocalDateTime.now();
        String totalAging  = computeTotalAging(allApprovals, latestReq, now);
        String lastComment = getLatestComment(allApprovals);
        String status      = latestReq.getStatus();

        if ("approved".equalsIgnoreCase(status) || "rejected".equalsIgnoreCase(status)
                || "returned".equalsIgnoreCase(status)) {
            dto.setApprovalCount(0L);
            dto.setPendingApprovers(null);
            dto.setUserAging("0 days 0 hrs 0 mins");
            dto.setTotalAging(totalAging);
            dto.setApproverComment(lastComment);
            return;
        }

        String currentApprover = allApprovals.stream()
                .filter(a -> a.getApprovalRecordId().equals(latestReq.getRecordNo()))
                .filter(a -> "pending".equals(a.getStatus()) && "request-info".equals(a.getApprovalStatus()))
                .min(Comparator.comparing(TbCategoryApprovals::getApprovalId))
                .map(TbCategoryApprovals::getApproverName).orElse(null);

        if ("request-info".equalsIgnoreCase(status)) {
            List<TbCategoryApprovals> filtered = allApprovals.stream()
                    .filter(a -> "pending".equals(a.getStatus())
                            && List.of("pending", "request-info").contains(a.getApprovalStatus()))
                    .filter(a -> allReqs.stream().anyMatch(r -> "request-info".equals(r.getStatus())
                            && r.getRecordNo().equals(a.getApprovalRecordId())))
                    .collect(Collectors.toList());
            dto.setApprovalCount((long) filtered.size());
            dto.setPendingApprovers(currentApprover);
            long aging1 = allApprovals.stream()
                    .filter(a -> a.getApprovalRecordId().equals(latestReq.getRecordNo()))
                    .filter(a -> "pending".equals(a.getStatus()) && "request-info".equals(a.getApprovalStatus()))
                    .filter(a -> currentApprover != null && currentApprover.equals(a.getApproverName()))
                    .filter(a -> a.getRecordDateTime() != null && a.getApprovedDate() != null)
                    .mapToLong(a -> Math.max(Duration.between(a.getRecordDateTime(), a.getApprovedDate()).toMinutes(), 0))
                    .sum();
            dto.setUserAging(fmtMins(aging1 + pausedMins(allApprovals, currentApprover)));
            dto.setTotalAging(totalAging);
            dto.setApproverComment(lastComment);
            return;
        }

        List<TbCategoryApprovals> filtered = allApprovals.stream()
                .filter(a -> "pending".equals(a.getStatus())
                        && List.of("pending", "readyForApproval").contains(a.getApprovalStatus()))
                .filter(a -> allReqs.stream().anyMatch(r -> "pending".equals(r.getStatus())
                        && r.getRecordNo().equals(a.getApprovalRecordId())))
                .collect(Collectors.toList());
        dto.setApprovalCount((long) filtered.size());

        String pendingApprover = filtered.stream()
                .filter(a -> "readyForApproval".equals(a.getApprovalStatus()))
                .min(Comparator.comparing(TbCategoryApprovals::getApprovalId))
                .map(TbCategoryApprovals::getApproverName)
                .orElseGet(() -> filtered.stream()
                        .min(Comparator.comparing(TbCategoryApprovals::getApprovalId))
                        .map(TbCategoryApprovals::getApproverName).orElse(null));
        dto.setPendingApprovers(pendingApprover);

        long currentMins = 0;
        if (pendingApprover != null) {
            Optional<LocalDateTime> latestRfa = filtered.stream()
                    .filter(a -> "readyForApproval".equals(a.getApprovalStatus())
                            && pendingApprover.equals(a.getApproverName()))
                    .map(TbCategoryApprovals::getRecordDateTime).filter(Objects::nonNull)
                    .max(LocalDateTime::compareTo);
            currentMins = Math.max(latestRfa.map(d -> Duration.between(d, now).toMinutes())
                    .orElseGet(() -> latestReq.getRecordDateTime() != null
                            ? Duration.between(latestReq.getRecordDateTime(), now).toMinutes() : 0L), 0);
        }
        dto.setUserAging(fmtMins(pausedMins(allApprovals, pendingApprover) + currentMins));
        dto.setTotalAging(totalAging);
        dto.setApproverComment(lastComment);
    }

    // ─── UTILITIES ────────────────────────────────────────────────────────────

    private long pausedMins(List<TbCategoryApprovals> approvals, String name) {
        if (name == null) return 0;
        return approvals.stream()
                .filter(a -> "request-info".equals(a.getStatus()) && "request-info".equals(a.getApprovalStatus()))
                .filter(a -> name.equals(a.getApproverName()))
                .filter(a -> a.getApprovedDate() != null && a.getRecordDateTime() != null)
                .mapToLong(a -> Math.max(Duration.between(a.getRecordDateTime(), a.getApprovedDate()).toMinutes(), 0))
                .sum();
    }

    private String computeTotalAging(List<TbCategoryApprovals> approvals,
                                     TbCategoryApprovalRequests req, LocalDateTime now) {
        LocalDateTime start = approvals.stream().map(TbCategoryApprovals::getRecordDateTime)
                .filter(Objects::nonNull).min(LocalDateTime::compareTo)
                .orElse(req.getRecordDateTime() != null ? req.getRecordDateTime() : now);
        LocalDateTime end = approvals.stream()
                .filter(a -> "pending".equals(a.getStatus()) && "pending".equals(a.getApprovalStatus()))
                .findAny().map(a -> now)
                .orElseGet(() -> approvals.stream().map(TbCategoryApprovals::getApprovedDate)
                        .filter(Objects::nonNull).max(LocalDateTime::compareTo).orElse(now));
        return fmtMins(Math.max(Duration.between(start, end).toMinutes(), 0));
    }

    private String getLatestComment(List<TbCategoryApprovals> approvals) {
        return approvals.stream()
                .filter(a -> !"pending".equals(a.getApprovalStatus()) && !"readyForApproval".equals(a.getApprovalStatus()))
                .filter(a -> a.getComments() != null)
                .max(Comparator.comparing(TbCategoryApprovals::getApprovalId))
                .map(TbCategoryApprovals::getComments).orElse(null);
    }

    private String fmtMins(long m) {
        return String.format("%d days %d hrs %d mins", m / 1440, (m / 60) % 24, m % 60);
    }

    private String resolveProjectName(tbPurchaseOrder po) {
        return hasValue(po.getNewProjectName()) ? po.getNewProjectName() : po.getProjectName();
    }

    // Revised quantity (poQtyNew) only when it has been set (> 0), otherwise the original
    // poOrderQuantity - same rule NonUplPoPendingQtyCalculator / combinedPurchaseOrderView use.
    private double parsePoQty(tbPurchaseOrder po) {
        Double qtyNew = po.getPoQtyNew();
        if (qtyNew != null && qtyNew > 0) return qtyNew;
        return po.getAmountDueLine() != null ? po.getAmountDueLine() : 0.0;
    }

    private void setDefaultApprovalFields(DccPOCombinedViewDTO dto) {
        dto.setApprovalCount(0L);
        dto.setPendingApprovers(null);
        dto.setApproverComment(null);
        dto.setUserAging("0 days 0 hrs 0 mins");
        dto.setTotalAging("0 days 0 hrs 0 mins");
    }

    private void validatePoNumbers(List<DCC> list) {
        List<Long> bad = list.stream()
                .filter(d -> !hasValue(d.getPoNumber())).map(DCC::getRecordNo).collect(Collectors.toList());
        if (!bad.isEmpty()) throw new DccPOProcessingException("Missing poNumber for DCC records: " + bad);
    }

    private boolean hasValue(String s) { return s != null && !s.trim().isEmpty(); }

    private boolean isPendingApproverColumn(String column) {
        return column != null && (column.equalsIgnoreCase("pendingApprovers")
                || column.equalsIgnoreCase("pendingApprover"));
    }

    // ─── FETCH CONTEXT ────────────────────────────────────────────────────────

    private static class FetchContext {
        final boolean isEmpty;
        final List<DCC> dccList;
        final long totalFiltered;
        final long approverFilteredTotal;
        final boolean fetchParentOnly;
        final Map<String, List<tbPurchaseOrder>>            poMap;
        final Map<Long,   TbCategoryApprovalRequests>       latestReqs;
        final Map<Long,   List<TbCategoryApprovalRequests>> allReqs;
        final Map<Long,   List<TbCategoryApprovals>>        approvMap;
        final Map<String, List<tb_PurchaseOrderUPL>>        uplMap;
        final Map<Long,   List<DCCLineItem>>                lnMap;
        final Map<String, tb_Site>                          siteBySiteId;
        final QuantityContext                               qtyCtx;  // null for parent-only

        FetchContext(List<DCC> dccList, long totalFiltered, long approverFilteredTotal,
                     boolean fetchParentOnly,
                     Map<String, List<tbPurchaseOrder>> poMap,
                     Map<Long, TbCategoryApprovalRequests> latestReqs,
                     Map<Long, List<TbCategoryApprovalRequests>> allReqs,
                     Map<Long, List<TbCategoryApprovals>> approvMap,
                     Map<String, List<tb_PurchaseOrderUPL>> uplMap,
                     Map<Long, List<DCCLineItem>> lnMap,
                     Map<String, tb_Site> siteBySiteId,
                     QuantityContext qtyCtx) {
            this.isEmpty               = false;
            this.dccList               = dccList;
            this.totalFiltered         = totalFiltered;
            this.approverFilteredTotal = approverFilteredTotal;
            this.fetchParentOnly       = fetchParentOnly;
            this.poMap                 = poMap;
            this.latestReqs            = latestReqs;
            this.allReqs               = allReqs;
            this.approvMap             = approvMap;
            this.uplMap                = uplMap;
            this.lnMap                 = lnMap;
            this.siteBySiteId          = siteBySiteId;
            this.qtyCtx                = qtyCtx;
        }

        static FetchContext empty() {
            return new FetchContext(List.of(), 0L, 0L, true,
                    Map.of(), Map.of(), Map.of(), Map.of(), null, null, null, null) {
                @Override boolean isEmpty() { return true; }
            };
        }
        boolean isEmpty() { return isEmpty; }
    }

    // ─── QUANTITY CONTEXT ─────────────────────────────────────────────────────

    private static class QuantityContext {
        /** "poNumber|poLineNumber|uplLine" → sum of delivered qty (non-incomplete/rejected DCCs) */
        final Map<String, Double> deliveredByUplKey;
        /** "poNumber|poLineNumber" → all UPLs for that PO line (for poLineAccQty calc) */
        final Map<String, List<tb_PurchaseOrderUPL>> uplByPoLine;
        /** "poNumber|poLineNumber|uplLine" → true if any DCCLineItem exists for that key */
        final Map<String, Boolean> dccLnExistsByKey;
        /** "poNumber|poLineNumber" → PO Pending Qty for non-UPL rows (see buildQuantityContext step 7) */
        final Map<String, Double> nonUplPendingByPoLine;

        QuantityContext(Map<String, Double> deliveredByUplKey,
                        Map<String, List<tb_PurchaseOrderUPL>> uplByPoLine,
                        Map<String, Boolean> dccLnExistsByKey,
                        Map<String, Double> nonUplPendingByPoLine) {
            this.deliveredByUplKey     = deliveredByUplKey;
            this.uplByPoLine           = uplByPoLine;
            this.dccLnExistsByKey      = dccLnExistsByKey;
            this.nonUplPendingByPoLine = nonUplPendingByPoLine;
        }
    }
}