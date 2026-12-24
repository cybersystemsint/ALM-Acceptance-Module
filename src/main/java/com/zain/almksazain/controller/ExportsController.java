package com.zain.almksazain.controller;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import javax.servlet.http.HttpServletResponse;
import javax.sql.DataSource;

import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.zain.almksazain.model.ExportJob;
import com.zain.almksazain.utlities.CapitalizationInvoiceColumns;
import com.zain.almksazain.utlities.ReceivedDateColumn;
import com.zain.almksazain.model.UplChangeRequest;
import com.zain.almksazain.repo.ExportJobRepository;
import com.zain.almksazain.services.DccPoCombinedService;
import com.zain.almksazain.services.PurchaseOrderExportService;
import com.zain.almksazain.services.UplChangeRequestService;
import com.zain.almksazain.specs.PoFilterBuilder;
import com.zain.almksazain.specs.QueryFilterBuilder;
import com.zain.almksazain.specs.RequestSerialNumberFilterBuilder;
import com.zain.almksazain.specs.SerialNumberFilterBuilder;
import com.zain.almksazain.specs.TagNumberFilterBuilder;
import com.zain.almksazain.specs.UplFilterBuilder;

@RestController
// Note: this app registers a global CorsFilter (see GlobalCorsConfig) that handles CORS at the
// filter level for every path, ahead of Spring MVC - so exposedHeaders here would be a no-op.
// Content-Disposition exposure (needed for export filenames) is configured there instead.
@CrossOrigin(origins = "*", allowedHeaders = "*", maxAge = 3600)
public class ExportsController {

    private static final Logger logger = LoggerFactory.getLogger(ExportsController.class);
    private static final int DEFAULT_FETCH_SIZE = 1000;
    private static final int MAX_ROWS_PER_SHEET = 1_000_000;
    private static final long PROGRESS_UPDATE_EVERY_N_ROWS = 5_000;
    private static final int MAX_UPL_EXPORT_RECORDS = 250_000;
    private static final int MAX_PO_EXPORT_RECORDS = 250_000;
    private static final int MAX_UPL_AUDIT_TRAIL_EXPORT_RECORDS = 250_000;

    // Each running export job holds a live SXSSFWorkbook plus an open streaming JDBC ResultSet
    // for its full duration - individually bounded, but with no limit here several large exports
    // (any mix of the 6 job types below) running at once could still exhaust the shared heap.
    // Caps how many run concurrently; extra jobs simply wait (status stays PENDING) until a slot
    // frees up rather than all starting immediately.
    private static final int MAX_CONCURRENT_EXPORTS = 3;
    private final java.util.concurrent.Semaphore exportSemaphore =
            new java.util.concurrent.Semaphore(MAX_CONCURRENT_EXPORTS);

    // How long a job waits for one of the MAX_CONCURRENT_EXPORTS slots before it fails as busy.
    // Without a limit, jobs stuck behind slots that never free up stayed PENDING forever.
    private static final long EXPORT_SLOT_WAIT_MINUTES = 15;

    /**
     * Runs an export job in one of the MAX_CONCURRENT_EXPORTS slots. Whatever happens, the job
     * ends DONE or FAILED: a job that can't get a slot in time, or that throws anything (including
     * an Error such as OutOfMemoryError, or an exception thrown before the job's own try block),
     * is marked FAILED with the reason, so the Download Tray stops polling and shows the error.
     */
    private void runWithExportGuard(String jobId, Runnable job) {
        boolean acquired;
        try {
            acquired = exportSemaphore.tryAcquire(EXPORT_SLOT_WAIT_MINUTES, java.util.concurrent.TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markExportJobFailed(jobId, "The export was interrupted before it started.");
            return;
        }
        if (!acquired) {
            logger.warn("Export job {} gave up after waiting {} minutes for an export slot", jobId, EXPORT_SLOT_WAIT_MINUTES);
            markExportJobFailed(jobId, "The export server is busy with other exports. Please try again later.");
            return;
        }
        try {
            job.run();
        } catch (Throwable t) {
            logger.error("Export job {} failed", jobId, t);
            markExportJobFailed(jobId, t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        } finally {
            exportSemaphore.release();
        }
    }

    // Marks the job FAILED unless it already finished.
    private void markExportJobFailed(String jobId, String errorMessage) {
        try {
            exportJobRepository.findById(jobId).ifPresent(job -> {
                if (ExportJob.STATUS_DONE.equals(job.getStatus()) || ExportJob.STATUS_FAILED.equals(job.getStatus())) {
                    return;
                }
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage(errorMessage);
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
            });
        } catch (Exception e) {
            logger.error("Could not mark export job {} as failed", jobId, e);
        }
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private PurchaseOrderExportService exportService;
    @Autowired
    private ExportJobRepository exportJobRepository;
    @Autowired
    private DccPoCombinedService dccPoCombinedService;
    @Autowired
    private UplChangeRequestService uplChangeRequestService;

    @Value("${app.export.dir:/data/app/logs/ALM/Exports/}")
    private String exportDir;

    // ============================================================================
    // Acceptance Report Export
    // ============================================================================

    // Starts an export job and returns immediately with a jobId. The actual work happens in
    // runAcceptanceReportExportJob(), off the request thread, and its result (the finished .xlsx)
    // is persisted to disk keyed by jobId — so the export survives the browser navigating away,
    // closing the tab, or losing connectivity. The client polls the status endpoint below and
    // downloads once status=DONE.
    @PostMapping(value = "/reports/v2/acceptanceReport/export")
    public ResponseEntity<Map<String, String>> startAcceptanceReportExport(@RequestBody String req) {
        logger.info("Acceptance report export requested : " + req);

        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType("acceptanceReport");
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);

        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runAcceptanceReportExportJob(jobId, req)));

        Map<String, String> resp = new HashMap<>();
        resp.put("jobId", jobId);
        return ResponseEntity.accepted().body(resp);
    }

    @GetMapping(value = "/reports/v2/acceptanceReport/export/{jobId}/status")
    public ResponseEntity<?> getAcceptanceReportExportStatus(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        Map<String, Object> resp = new HashMap<>();
        resp.put("jobId", job.getJobId());
        resp.put("status", job.getStatus());
        resp.put("rowsWritten", job.getRowsWritten());
        resp.put("sheetCount", job.getSheetCount());
        resp.put("fileName", job.getFileName());
        resp.put("errorMessage", job.getErrorMessage());
        return ResponseEntity.ok(resp);
    }

    @GetMapping(value = "/reports/v2/acceptanceReport/export/{jobId}/download")
    public ResponseEntity<?> downloadAcceptanceReportExport(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        if (!ExportJob.STATUS_DONE.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Export not ready yet, status=" + job.getStatus());
        }
        File file = new File(job.getFilePath());
        if (!file.exists()) {
            return ResponseEntity.status(HttpStatus.GONE).body("Export file no longer available");
        }

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        responseHeaders.add("Content-Disposition", "attachment; filename=" + job.getFileName());
        return ResponseEntity.ok().headers(responseHeaders).body(new FileSystemResource(file));
    }

    private void runAcceptanceReportExportJob(String jobId, String req) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("Export job {} disappeared before it could start", jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        JsonObject obj     = JsonParser.parseString(req).getAsJsonObject();
        String poNumber    = obj.has("poNumber")    ? obj.get("poNumber").getAsString()    : "0";
        String columnName  = obj.has("columnName")  ? obj.get("columnName").getAsString()  : "";
        String searchQuery = obj.has("searchQuery") ? obj.get("searchQuery").getAsString() : "";
        int limit          = obj.has("limit")       ? obj.get("limit").getAsInt()          : -1;

        Map<String, String> searchableColumns = buildSearchableColumns();
        Set<String> numericColumns            = buildNumericColumns();

        StringBuilder where = new StringBuilder();
        List<Object> whereParams = new ArrayList<>();
        buildWhereClause(obj, poNumber, columnName, searchQuery,
                searchableColumns, numericColumns, where, whereParams);

        // No DISTINCT — AR_latest subquery in buildBaseFrom already
        // guarantees one AR row per DCC. DISTINCT on 36 cols forces full sort = slow.
        String exportSql = "SELECT "
                + "DCC.recordNo        AS requestId, "
                + "DCC.status          AS requestStatus, "
                + "DCC.isReceived      AS isReceived, "
                + "DCC.acceptanceType  AS acceptanceType, "
                + "HD.typeLookUpCode   AS typeLookUpCode, "
                + "DCC.poNumber        AS poNumber, "
                + "HD.releaseNum       AS releaseNumber, "
                + "LN2.lineNumber      AS poLineNumber, "
                + "CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.poLineItemCode ELSE HD.itemPartNumber END AS poPartNumber, "
                + "CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.poLineDescription ELSE HD.poLineDescription END AS poLineDescription, "
                + "CASE WHEN HD.serialControl = 'NO CONTROL' THEN 'NO' ELSE 'YES' END AS poItemSerializedStatus, "
                + "'SAR'               AS currency, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.poLineUnitPrice ELSE HD.unitPriceInPoCurrency END) AS unitPrice, "
                + "LN2.locationName    AS siteId, "
                + "rg.regionName       AS region, "
                + "siteType.siteTypeName AS siteTypeName, "
                + "HD.newProjectName   AS newProjectName, "
                + "DATE_FORMAT(CAST(LN2.dateInService AS DATE),'%e-%b-%Y') AS inServiceDate, "
                + "LN2.uplLineNumber   AS uplLineNumber, "
                + "upl.uplLineItemCode AS uplPartNumber, "
                + "upl.uplLineDescription AS uplItemDescription, "
                + "LN2.actualItemCode  AS actualPartNumber, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.uplItemSerialized ELSE HD.vendorSerialNumberYN END) AS uplItemSerializedStatus, "
                + "LN2.serialNumber    AS serialNumber, "
                + "LN2.tagNumber       AS tagNumber, "
                + "LN2.linkId          AS linkId, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.activeOrPassive ELSE HD.activeOrPassive END) AS activeOrPassive, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.zainItemCategoryCode ELSE HD.itemCategoryInventory END) AS uplItemCategoryCode, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.zainItemCategoryDescription ELSE HD.inventoryCategoryDescription END) AS uplItemCategoryCodeDescription, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.uplLineUnitPrice ELSE NULL END) AS uplLineUnitPrice, "
                + "LN2.deliveredQty    AS acceptanceUplQty, "
                + "LN2.poAcceptanceQty AS acceptancePoQty, "
                + "((CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.uplLineUnitPrice ELSE HD.unitPriceInPoCurrency END) * LN2.deliveredQty) AS totalAcceptanceAmount, "
                + "HD.vendorName       AS vendorName, "
                + "DCC.createdDate     AS createdDate, "   // timestamps, written as Excel dates and times
                + "DCC.approvedDate    AS approvalDate, "
                + ReceivedDateColumn.SELECT_RAW
                + CapitalizationInvoiceColumns.SELECT_RAW
                + "LN2.scopeOfWork     AS scopeOfWork "
                + buildBaseFrom()
                + where
                + " GROUP BY DCC.recordNo, LN2.recordNo"
                + " ORDER BY DCC.recordNo DESC, LN2.recordNo DESC"
                + (limit > 0 ? " LIMIT " + limit : "");

        final List<String> headers     = buildHeaders();
        final List<String> fields      = buildFields();
        final List<Object> finalParams = new ArrayList<>(whereParams);
        final int fieldCount           = fields.size();

        final Set<String> numericFields = new HashSet<>(Arrays.asList(
                "poLineNumber", "unitPrice", "uplLineUnitPrice",
                "acceptanceUplQty", "acceptancePoQty", "totalAcceptanceAmount"
        ));

        File dir = new File(exportDir);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        // Stored file keeps a jobId suffix so two exports finishing in the same second never
        // collide on disk. The user-facing download name (job.fileName, used for the
        // Content-Disposition header) is computed separately, from the completion time, once
        // the export has actually succeeded - it's never used as a path.
        String storedFileName = "acceptance_report_"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                + "_" + jobId.substring(0, 8) + ".xlsx";
        File outFile = new File(dir, storedFileName);

        SXSSFWorkbook workbook = new SXSSFWorkbook(2000);
        long[] totalRows = {0};
        int[] sheetCount = {0};
        boolean success = false;
        String errorMessage = null;

        try (Connection conn = dataSource.getConnection()) {
            conn.setReadOnly(true);
            conn.setAutoCommit(false);
            boolean committed = false;
            try {
                try (PreparedStatement sqlMode = conn.prepareStatement(
                        "SET SESSION sql_mode=(SELECT REPLACE(@@sql_mode,'ONLY_FULL_GROUP_BY',''))")) {
                    sqlMode.execute();
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        exportSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                    ps.setFetchSize(Integer.MIN_VALUE); // MySQL true streaming

                    int idx = 1;
                    for (Object p : finalParams) ps.setObject(idx++, p);

                    CellStyle headerStyle = buildHeaderStyle(workbook);
                    CellStyle wholeNumberStyle = buildWholeNumberStyle(workbook);
                    CellStyle preciseNumberStyle = buildPreciseNumberStyle(workbook);
                    // Created / Approval / Received and the invoice dates: date and time, as the capitalization
                    // export writes its invoice dates
                    Set<String> dateTimeFields = new HashSet<>(CapitalizationInvoiceColumns.DATE_FIELDS);
                    dateTimeFields.addAll(Arrays.asList("createdDate", "approvalDate", ReceivedDateColumn.FIELD));
                    CellStyle dateTimeCellStyle = workbook.createCellStyle();
                    dateTimeCellStyle.setDataFormat(workbook.getCreationHelper().createDataFormat()
                            .getFormat("dd-mmm-yyyy hh:mm"));
                    dateTimeCellStyle.setAlignment(HorizontalAlignment.CENTER);

                    Sheet[] sheetRef = {workbook.createSheet(sheetName(1))};
                    sheetCount[0] = 1;
                    writeHeaderRow(sheetRef[0], headers, headerStyle);
                    int[] rowIdx = {1};

                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            if (rowIdx[0] > MAX_ROWS_PER_SHEET) {
                                sheetCount[0]++;
                                sheetRef[0] = workbook.createSheet(sheetName(sheetCount[0]));
                                writeHeaderRow(sheetRef[0], headers, headerStyle);
                                rowIdx[0] = 1;
                            }
                            Row row = sheetRef[0].createRow(rowIdx[0]++);
                            for (int i = 0; i < fieldCount; i++) {
                                String field = fields.get(i);
                                Cell cell    = row.createCell(i);
                                if (numericFields.contains(field)) {
                                    double d = rs.getDouble(field);
                                    if (rs.wasNull()) {
                                        cell.setBlank();
                                    } else {
                                        cell.setCellValue(d);
                                        cell.setCellStyle(pickNumberStyle(d, wholeNumberStyle, preciseNumberStyle));
                                    }
                                } else if (dateTimeFields.contains(field)) {
                                    Timestamp ts = rs.getTimestamp(field);
                                    if (ts == null) {
                                        cell.setBlank();
                                    } else {
                                        cell.setCellValue(new java.util.Date(ts.getTime()));
                                        cell.setCellStyle(dateTimeCellStyle);
                                    }
                                } else {
                                    String val = rs.getString(field);
                                    cell.setCellValue(val != null ? val : "");
                                }
                            }
                            totalRows[0]++;
                            if (totalRows[0] % PROGRESS_UPDATE_EVERY_N_ROWS == 0) {
                                job.setRowsWritten(totalRows[0]);
                                job.setSheetCount(sheetCount[0]);
                                exportJobRepository.save(job);
                            }
                        }
                    }
                }
                conn.commit();
                committed = true;
            } finally {
                // Guarantee the transaction never lingers open on this pooled connection -
                // an uncommitted transaction left on a returned connection can sit holding
                // locks for hours (this is exactly what previously blocked schema changes
                // on tb_DCC_LN for 3.5 hours).
                if (!committed) {
                    try {
                        conn.rollback();
                    } catch (Exception rollbackEx) {
                        logger.warn("Rollback failed for export job {}: {}", jobId, rollbackEx.getMessage());
                    }
                }
            }

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            success = true;

        } catch (Exception e) {
            logger.error("Acceptance report export job {} failed", jobId, e);
            errorMessage = e.getMessage();
        } finally {
            workbook.dispose();
        }

        LocalDateTime completedAt = LocalDateTime.now();
        job.setRowsWritten(totalRows[0]);
        job.setSheetCount(sheetCount[0]);
        job.setCompletedAt(completedAt);
        if (success) {
            job.setStatus(ExportJob.STATUS_DONE);
            String filterTag = acceptanceReportHasFilters(obj, poNumber, columnName, searchQuery) ? "_FILTERED" : "";
            job.setFileName("RECEIVING_REPORT" + filterTag + "_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
        } else {
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(errorMessage);
            if (outFile.exists()) {
                outFile.delete();
            }
        }
        exportJobRepository.save(job);
    }

    private String sheetName(int sheetNumber) {
        return sheetNumber == 1 ? "Acceptance Report" : "Acceptance Report (" + sheetNumber + ")";
    }

    /** True if the request narrows the result set beyond the report's unfiltered default. */
    private boolean acceptanceReportHasFilters(JsonObject obj, String poNumber,
                                               String columnName, String searchQuery) {
        if (!"0".equalsIgnoreCase(poNumber)) return true;
        if (!columnName.isEmpty() && !searchQuery.isEmpty()) return true;
        return obj.has("filterBy") && obj.get("filterBy").isJsonObject()
                && obj.getAsJsonObject("filterBy").size() > 0;
    }

    private void writeHeaderRow(Sheet sheet, List<String> headers, CellStyle headerStyle) {
        Row headerRow = sheet.createRow(0);
        for (int i = 0; i < headers.size(); i++) {
            Cell cell = headerRow.createCell(i);
            cell.setCellValue(headers.get(i));
            cell.setCellStyle(headerStyle);
        }
    }

    // ============================================================================
    // Aging Report / Full Aging Report Export
    //
    // Both report types share the exact same column set (verified against both
    // grids' column definitions) and the same underlying row shape - a flat
    // Map<String,Object> per DCC, already fully filtered and aggregated by
    // DccPoCombinedService's getAgingReportForExport/getFullAgingReportForExport
    // (RQ: stream-export rollout). Unlike the acceptance-report export above, the
    // read side here isn't a raw streaming SQL query - it reuses the same in-memory
    // "load all matching rows, then filter" logic the interactive fetch endpoint
    // already relies on for filter accuracy, so the source rows are fully
    // materialized before writing starts. The write side still streams via
    // SXSSFWorkbook, which is what actually bounds memory at scale.
    // ============================================================================

    private static final List<String> AGING_REPORT_EXPORT_HEADERS = Arrays.asList(
            "Request No", "PO Number", "Project Name", "Acceptance Type", "Status",
            "Created Date", "Approval Date", "Request Amount (SAR)", "Location",
            "Scope of Work", "In Service Date", "Vendor", "Requested By",
            "Remaining Approval Count", "Pending Approver", "Department",
            "User Aging", "User Aging (In days)", "Total Aging", "Total Aging (In days)"
    );

    private static final List<String> AGING_REPORT_EXPORT_FIELDS = Arrays.asList(
            "recordNo", "poNumber", "projectName", "dccAcceptanceType", "dccStatus",
            "dccCreatedDate", "dateApproved", "requestAmountSAR", "lnLocationName",
            "lnScopeOfWork", "lnInserviceDate", "vendorName", "requestedBy",
            "approvalCount", "pendingApprovers", "departmentName",
            "userAging", "userAgingInDays", "totalAging", "totalAgingInDays"
    );

    @PostMapping(value = "/reports/v2/agingReport/export")
    public ResponseEntity<Map<String, String>> startAgingReportExport(@RequestBody String req) {
        logger.info("Aging report export requested : " + req);
        return startAgingLikeReportExport("agingReport", req);
    }

    @GetMapping(value = "/reports/v2/agingReport/export/{jobId}/status")
    public ResponseEntity<?> getAgingReportExportStatus(@PathVariable String jobId) {
        return getAgingLikeExportStatus(jobId);
    }

    @GetMapping(value = "/reports/v2/agingReport/export/{jobId}/download")
    public ResponseEntity<?> downloadAgingReportExport(@PathVariable String jobId) {
        return downloadAgingLikeExport(jobId);
    }

    @PostMapping(value = "/reports/v2/fullAgingReport/export")
    public ResponseEntity<Map<String, String>> startFullAgingReportExport(@RequestBody String req) {
        logger.info("Full aging report export requested : " + req);
        return startAgingLikeReportExport("fullAgingReport", req);
    }

    @GetMapping(value = "/reports/v2/fullAgingReport/export/{jobId}/status")
    public ResponseEntity<?> getFullAgingReportExportStatus(@PathVariable String jobId) {
        return getAgingLikeExportStatus(jobId);
    }

    @GetMapping(value = "/reports/v2/fullAgingReport/export/{jobId}/download")
    public ResponseEntity<?> downloadFullAgingReportExport(@PathVariable String jobId) {
        return downloadAgingLikeExport(jobId);
    }

    private ResponseEntity<Map<String, String>> startAgingLikeReportExport(String reportType, String req) {
        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType(reportType);
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);

        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runAgingLikeReportExportJob(reportType, jobId, req)));

        Map<String, String> resp = new HashMap<>();
        resp.put("jobId", jobId);
        return ResponseEntity.accepted().body(resp);
    }

    private ResponseEntity<?> getAgingLikeExportStatus(String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        Map<String, Object> resp = new HashMap<>();
        resp.put("jobId", job.getJobId());
        resp.put("status", job.getStatus());
        resp.put("rowsWritten", job.getRowsWritten());
        resp.put("sheetCount", job.getSheetCount());
        resp.put("fileName", job.getFileName());
        resp.put("errorMessage", job.getErrorMessage());
        return ResponseEntity.ok(resp);
    }

    private ResponseEntity<?> downloadAgingLikeExport(String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        if (!ExportJob.STATUS_DONE.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Export not ready yet, status=" + job.getStatus());
        }
        File file = new File(job.getFilePath());
        if (!file.exists()) {
            return ResponseEntity.status(HttpStatus.GONE).body("Export file no longer available");
        }

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        responseHeaders.add("Content-Disposition", "attachment; filename=" + job.getFileName());
        return ResponseEntity.ok().headers(responseHeaders).body(new FileSystemResource(file));
    }

    private void runAgingLikeReportExportJob(String reportType, String jobId, String req) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("Export job {} disappeared before it could start", jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        boolean isAgingReport = "agingReport".equals(reportType);

        JsonObject obj = JsonParser.parseString(req).getAsJsonObject();
        AgingReportRequestParser.ParsedRequest parsed = AgingReportRequestParser.parse(obj);
        // "Received" is for Zain users only: vendors (their own supplierId) get neither the column nor its filter.
        boolean vendorExport = AgingReportController.isVendorRequest(parsed.supplierId());
        Map<String, String> exportFilters = new java.util.LinkedHashMap<>(parsed.filters());
        if (vendorExport) {
            exportFilters.keySet().removeIf(k -> AgingReportController.ZAIN_ONLY_FIELDS.stream().anyMatch(f -> f.equalsIgnoreCase(k)));
        }
        List<String> exportHeaders = new ArrayList<>(AGING_REPORT_EXPORT_HEADERS);
        List<String> exportFields = new ArrayList<>(AGING_REPORT_EXPORT_FIELDS);
        if (!vendorExport) {
            int after = exportFields.indexOf("dccStatus") + 1;
            exportHeaders.add(after, "Received");
            exportFields.add(after, "isReceived");
        }

        List<Map<String, Object>> rows = isAgingReport
                ? dccPoCombinedService.getAgingReportForExport(parsed.supplierId(), exportFilters)
                : dccPoCombinedService.getFullAgingReportForExport(parsed.supplierId(), exportFilters);

        File dir = new File(exportDir);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        String storedFileName = (isAgingReport ? "aging_report_" : "full_aging_report_")
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                + "_" + jobId.substring(0, 8) + ".xlsx";
        File outFile = new File(dir, storedFileName);

        String sheetLabel = isAgingReport ? "Aging Report" : "Full Aging Report";
        SXSSFWorkbook workbook = new SXSSFWorkbook(2000);
        long[] totalRows = {0};
        int[] sheetCount = {0};
        boolean success = false;
        String errorMessage = null;

        try {
            CellStyle headerStyle = buildHeaderStyle(workbook);
            CellStyle wholeNumberStyle = buildWholeNumberStyle(workbook);
            CellStyle preciseNumberStyle = buildPreciseNumberStyle(workbook);

            Sheet[] sheetRef = {workbook.createSheet(sheetLabel)};
            sheetCount[0] = 1;
            writeHeaderRow(sheetRef[0], exportHeaders, headerStyle);
            int[] rowIdx = {1};

            for (Map<String, Object> rowData : rows) {
                if (rowIdx[0] > MAX_ROWS_PER_SHEET) {
                    sheetCount[0]++;
                    sheetRef[0] = workbook.createSheet(sheetLabel + " (" + sheetCount[0] + ")");
                    writeHeaderRow(sheetRef[0], exportHeaders, headerStyle);
                    rowIdx[0] = 1;
                }
                Row row = sheetRef[0].createRow(rowIdx[0]++);
                for (int i = 0; i < exportFields.size(); i++) {
                    Object value = rowData.get(exportFields.get(i));
                    Cell cell = row.createCell(i);
                    if (value == null) {
                        cell.setBlank();
                    } else if (value instanceof Number) {
                        double d = ((Number) value).doubleValue();
                        cell.setCellValue(d);
                        cell.setCellStyle(pickNumberStyle(d, wholeNumberStyle, preciseNumberStyle));
                    } else {
                        cell.setCellValue(value.toString());
                    }
                }
                totalRows[0]++;
                if (totalRows[0] % PROGRESS_UPDATE_EVERY_N_ROWS == 0) {
                    job.setRowsWritten(totalRows[0]);
                    job.setSheetCount(sheetCount[0]);
                    exportJobRepository.save(job);
                }
            }

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            success = true;

        } catch (Exception e) {
            logger.error("{} export job {} failed", reportType, jobId, e);
            errorMessage = e.getMessage();
        } finally {
            workbook.dispose();
        }

        LocalDateTime completedAt = LocalDateTime.now();
        job.setRowsWritten(totalRows[0]);
        job.setSheetCount(sheetCount[0]);
        job.setCompletedAt(completedAt);
        if (success) {
            job.setStatus(ExportJob.STATUS_DONE);
            String namePrefix = isAgingReport ? "AGING_REPORT" : "FULL_AGING_REPORT";
            job.setFileName(namePrefix + "_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
        } else {
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(errorMessage);
            if (outFile.exists()) {
                outFile.delete();
            }
        }
        exportJobRepository.save(job);
    }

    // ============================================================================
    // Capitalization Report Export
    // ============================================================================

    @PostMapping(value = "/reports/v2/capitalizationReport/export")
    public ResponseEntity<Map<String, String>> startCapitalizationReportExport(@RequestBody String req) {
        logger.info("Capitalization report export requested : " + req);

        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType("capitalizationReport");
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);

        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runCapitalizationReportExportJob(jobId, req)));

        Map<String, String> resp = new HashMap<>();
        resp.put("jobId", jobId);
        return ResponseEntity.accepted().body(resp);
    }

    @GetMapping(value = "/reports/v2/capitalizationReport/export/{jobId}/status")
    public ResponseEntity<?> getCapitalizationReportExportStatus(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        Map<String, Object> resp = new HashMap<>();
        resp.put("jobId", job.getJobId());
        resp.put("status", job.getStatus());
        resp.put("rowsWritten", job.getRowsWritten());
        resp.put("sheetCount", job.getSheetCount());
        resp.put("fileName", job.getFileName());
        resp.put("errorMessage", job.getErrorMessage());
        return ResponseEntity.ok(resp);
    }

    @GetMapping(value = "/reports/v2/capitalizationReport/export/{jobId}/download")
    public ResponseEntity<?> downloadCapitalizationReportExport(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        if (!ExportJob.STATUS_DONE.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Export not ready yet, status=" + job.getStatus());
        }
        File file = new File(job.getFilePath());
        if (!file.exists()) {
            return ResponseEntity.status(HttpStatus.GONE).body("Export file no longer available");
        }

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        responseHeaders.add("Content-Disposition", "attachment; filename=" + job.getFileName());
        return ResponseEntity.ok().headers(responseHeaders).body(new FileSystemResource(file));
    }

    private void runCapitalizationReportExportJob(String jobId, String req) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("Export job {} disappeared before it could start", jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        JsonObject obj = JsonParser.parseString(req).getAsJsonObject();

        Map<String, String> searchableColumns = new HashMap<>();
        searchableColumns.put("requestId",                      "DCC.recordNo");
        searchableColumns.put("poNumber",                       "DCC.poNumber");
        searchableColumns.put("poLineNumber",                   "LN2.lineNumber");
        searchableColumns.put("uplLineNumber",                  "LN2.uplLineNumber");
        searchableColumns.put("siteId",                         "LN2.locationName");
        searchableColumns.put("linkId",                         "LN2.linkId");
        searchableColumns.put("isd",                            "LN2.dateInService");
        searchableColumns.put("region",                         "rg.regionName");
        searchableColumns.put("siteTypeName",                   "siteType.siteTypeName");
        searchableColumns.put("projectName",                    "(CASE WHEN HD.newProjectName IS NULL OR LENGTH(TRIM(HD.newProjectName)) = 0 THEN HD.projectName ELSE HD.newProjectName END)");
        searchableColumns.put("description",                    "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.uplLineDescription ELSE HD.poLineDescription END)");
        searchableColumns.put("quantity",                       "LN2.deliveredQty");
        searchableColumns.put("partNumber",                     "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN (CASE WHEN LENGTH(LN2.actualItemCode) > 0 THEN LN2.actualItemCode ELSE upl.uplLineItemCode END) ELSE HD.itemPartNumber END)");
        searchableColumns.put("itemSerializedStatus", "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN (CASE WHEN UPPER(TRIM(upl.uplItemSerialized)) IN ('YES','Y','TRUE','1') THEN 'YES' WHEN UPPER(TRIM(upl.uplItemSerialized)) IN ('NO','N','FALSE','0') THEN 'NO' ELSE NULL END) ELSE (CASE WHEN UPPER(TRIM(HD.vendorSerialNumberYN)) IN ('YES','Y','TRUE','1') THEN 'YES' WHEN UPPER(TRIM(HD.vendorSerialNumberYN)) IN ('NO','N','FALSE','0') THEN 'NO' ELSE NULL END) END)");
        searchableColumns.put("serialNumber",                   "LN2.serialNumber");
        searchableColumns.put("uplItemCategoryCodeDescription", "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.zainItemCategoryDescription ELSE HD.inventoryCategoryDescription END)");
        searchableColumns.put("faBookingAmount",                "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN (upl.uplLineUnitPrice * LN2.deliveredQty) ELSE (HD.unitPriceInPoCurrency * LN2.deliveredQty) END)");
        searchableColumns.put("currency",                       "'SAR'");
        searchableColumns.put("tagNumber",                      "LN2.tagNumber");
        searchableColumns.put("isReceived",                     "DCC.isReceived");
        searchableColumns.put("receiveddate",                   "rec.approvedDate");
        searchableColumns.put("recordNo",                       "DCC.recordNo");
        searchableColumns.putAll(CapitalizationInvoiceColumns.searchableColumns());

        Set<String> numericColumns = new HashSet<>(Arrays.asList(
                "requestId", "poLineNumber", "uplLineNumber", "sequenceNo", "quantity"
        ));

        Set<String> controlKeys = new HashSet<>(Arrays.asList(
                "poNumber",
                "receivedDateFrom", "receivedDateTo", "isdFrom", "isdTo",
                "page", "size", "sort", "filters", "columnName", "searchQuery"
        ));

        JsonObject filtersObj = new JsonObject();
        if (obj.has("filters") && obj.get("filters").isJsonObject()) {
            filtersObj = obj.getAsJsonObject("filters");
        } else {
            for (Map.Entry<String, JsonElement> ent : obj.entrySet()) {
                String key = ent.getKey();
                if (controlKeys.contains(key)) continue;
                JsonElement val = ent.getValue();
                if (val == null || val.isJsonNull()) continue;
                if (val.isJsonPrimitive()) filtersObj.add(key, val);
            }
            if (obj.has("columnName") && obj.has("searchQuery")) {
                String col = obj.get("columnName").getAsString();
                String q   = obj.get("searchQuery").getAsString();
                if (col != null && !col.trim().isEmpty() && q != null && !q.trim().isEmpty()) {
                    filtersObj.add(col, new JsonPrimitive(q));
                }
            }
        }

        StringBuilder whereClause = new StringBuilder();
        List<Object> params = new ArrayList<>();

        // FIX: handle poNumber with the same exact-match + "0" guard as the fetch endpoint
        String poNumber = obj.has("poNumber") ? obj.get("poNumber").getAsString() : "0";
        if (!poNumber.equalsIgnoreCase("0") && !poNumber.isEmpty()) {
            whereClause.append(" AND DCC.poNumber = ?");
            params.add(poNumber);
        }

        for (Map.Entry<String, JsonElement> entry : filtersObj.entrySet()) {
            String columnKey = entry.getKey();
            if (!searchableColumns.containsKey(columnKey)) continue;
            String rawValue = entry.getValue().getAsString();
            if (rawValue == null) continue;
            rawValue = rawValue.trim();
            if (rawValue.isEmpty()) continue;

            String sqlCol = searchableColumns.get(columnKey);
            if ("receiveddate".equals(columnKey) || "isd".equals(columnKey)
                    || CapitalizationInvoiceColumns.DATE_FIELDS.contains(columnKey)) continue;

            if (rawValue.contains(",")) {
                String[] tokens = Arrays.stream(rawValue.split(","))
                        .map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
                if (tokens.length == 0) continue;
                if (numericColumns.contains(columnKey)) {
                    whereClause.append(" AND ").append(sqlCol).append(" IN (")
                            .append(String.join(",", Collections.nCopies(tokens.length, "?"))).append(") ");
                    for (String t : tokens) params.add(t);
                } else {
                    whereClause.append(" AND (");
                    for (int i = 0; i < tokens.length; i++) {
                        if (i > 0) whereClause.append(" OR ");
                        whereClause.append("LOWER(").append(sqlCol).append(") LIKE LOWER(?)");
                        params.add("%" + tokens[i] + "%");
                    }
                    whereClause.append(") ");
                }
            } else {
                if (numericColumns.contains(columnKey)) {
                    whereClause.append(" AND ").append(sqlCol).append(" = ? ");
                    params.add(rawValue);
                } else {
                    whereClause.append(" AND LOWER(").append(sqlCol).append(") LIKE LOWER(?) ");
                    params.add("%" + rawValue + "%");
                }
            }
        }
        String receivedDateFrom = convertToSqlDate(obj.has("receivedDateFrom") ? obj.get("receivedDateFrom").getAsString() : "");
        String receivedDateTo   = convertToSqlDate(obj.has("receivedDateTo")   ? obj.get("receivedDateTo").getAsString()   : "");
        if (!receivedDateFrom.isEmpty() && !receivedDateTo.isEmpty()) {
            whereClause.append(" AND DATE(rec.approvedDate) BETWEEN ? AND ? ");
            params.add(receivedDateFrom); params.add(receivedDateTo);
        } else if (!receivedDateFrom.isEmpty()) {
            whereClause.append(" AND DATE(rec.approvedDate) >= ? ");
            params.add(receivedDateFrom);
        } else if (!receivedDateTo.isEmpty()) {
            whereClause.append(" AND DATE(rec.approvedDate) <= ? ");
            params.add(receivedDateTo);
        }

        String isdFrom = convertToSqlDate(obj.has("isdFrom") ? obj.get("isdFrom").getAsString() : "");
        String isdTo   = convertToSqlDate(obj.has("isdTo")   ? obj.get("isdTo").getAsString()   : "");
        if (!isdFrom.isEmpty() && !isdTo.isEmpty()) {
            whereClause.append(" AND DATE(LN2.dateInService) BETWEEN ? AND ? ");
            params.add(isdFrom); params.add(isdTo);
        } else if (!isdFrom.isEmpty()) {
            whereClause.append(" AND DATE(LN2.dateInService) >= ? ");
            params.add(isdFrom);
        } else if (!isdTo.isEmpty()) {
            whereClause.append(" AND DATE(LN2.dateInService) <= ? ");
            params.add(isdTo);
        }

        // Invoice Submission / Last Invoice Update date ranges: {field}From / {field}To (grid) or {field}Start / {field}End
        // (Filter By dialog), as on the page
        whereClause.append(CapitalizationInvoiceColumns.dateRanges(
                k -> obj.has(k) && !obj.get(k).isJsonNull() ? obj.get(k).getAsString() : null, params));

        String baseSql = " FROM tb_DCC DCC "
                + "JOIN ( "
                + "    SELECT t.acceptanceRequestRecordNo, MAX(t.recordNo) AS recordNo "
                + "    FROM tb_Category_Approval_Requests t "
                + "    WHERE t.status = 'approved' AND t.received = 1 "
                + "    GROUP BY t.acceptanceRequestRecordNo "
                + ") AR_latest ON DCC.recordNo = AR_latest.acceptanceRequestRecordNo "
                // Received date: when the request was received, i.e. its last chain (one per scope) was received
                + "LEFT JOIN ( "
                + "    SELECT car.acceptanceRequestRecordNo, MAX(r.approvedDate) AS approvedDate "
                + "    FROM tb_AcceptanceRequest_Receipt r "
                + "    JOIN tb_Category_Approval_Requests car ON car.recordNo = r.categoryApprovalRequestId "
                + "    WHERE r.approvalStatus = 'received' AND car.status = 'approved' AND car.received = 1 "
                + "    GROUP BY car.acceptanceRequestRecordNo "
                + ") rec ON rec.acceptanceRequestRecordNo = DCC.recordNo "
                + "JOIN tb_DCC_LN LN2 ON DCC.recordNo = LN2.dccId "
                // The PO line of the request line (joining on the PO number alone multiplied every line by all PO lines)
                + "JOIN tb_PurchaseOrder HD ON HD.poNumber = DCC.poNumber AND HD.lineNumber = LN2.lineNumber "
                + "LEFT JOIN tb_PurchaseOrderUPL upl ON DCC.poNumber = upl.poNumber AND LN2.uplLineNumber = upl.uplLine AND upl.poLineNumber = LN2.lineNumber AND upl.status = 'ACTIVE' "
                + "LEFT JOIN tb_Site site ON LN2.locationName COLLATE utf8mb4_general_ci = site.siteId COLLATE utf8mb4_general_ci "
                + "LEFT JOIN tb_Site_Type siteType ON site.siteTypeId COLLATE utf8mb4_general_ci = siteType.recordNo COLLATE utf8mb4_general_ci "
                + "LEFT JOIN tb_Region rg ON site.regionId COLLATE utf8mb4_general_ci = rg.recordNo COLLATE utf8mb4_general_ci "
                + CapitalizationInvoiceColumns.JOIN
                + "WHERE (0 <> (CASE WHEN LENGTH(LN2.uplLineNumber) > 0 "
                + "  THEN (LN2.uplLineNumber = upl.uplLine AND upl.poLineNumber = LN2.lineNumber AND upl.poNumber = DCC.poNumber) "
                + "  ELSE (HD.lineNumber = LN2.lineNumber AND HD.poNumber = DCC.poNumber) END)) "
                + "AND DCC.isReceived = 'Yes' AND DCC.status IN ('approved-received', 'approved', 'awaiting-approval') "
                + whereClause;

        String sql = "SELECT "
                + "DCC.recordNo AS requestNo, "
                + "DCC.poNumber AS poNumber, "
                + "LN2.lineNumber AS poLineNumber, "
                + "LN2.uplLineNumber AS uplLineNumber, "
                + "LN2.locationName AS siteId, "
                + "LN2.linkId AS linkId, "
                + "LN2.dateInService AS isd, "
                + "rg.regionName AS region, "
                + "siteType.siteTypeName AS siteTypeName, "
                + "(CASE WHEN HD.newProjectName IS NULL OR LENGTH(TRIM(HD.newProjectName)) = 0 THEN HD.projectName ELSE HD.newProjectName END) AS projectName, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.uplLineDescription ELSE HD.poLineDescription END) AS description, "
                + "LN2.deliveredQty AS quantity, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN (CASE WHEN LENGTH(LN2.actualItemCode) > 0 THEN LN2.actualItemCode ELSE upl.uplLineItemCode END) ELSE HD.itemPartNumber END) AS partNumber, "
                // Non-UPL rows (blank uplLineNumber - no upl row) take serialized status, category
                // description and price from the PO line; UPL rows use their ACTIVE UPL row (see join).
                // Kept identical to ReportsController's /reports/v2/capitalizationReport.
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN (CASE WHEN UPPER(TRIM(upl.uplItemSerialized)) IN ('YES','Y','TRUE','1') THEN 'YES' WHEN UPPER(TRIM(upl.uplItemSerialized)) IN ('NO','N','FALSE','0') THEN 'NO' ELSE NULL END) ELSE (CASE WHEN UPPER(TRIM(HD.vendorSerialNumberYN)) IN ('YES','Y','TRUE','1') THEN 'YES' WHEN UPPER(TRIM(HD.vendorSerialNumberYN)) IN ('NO','N','FALSE','0') THEN 'NO' ELSE NULL END) END) AS itemSerializedStatus, "
                + "LN2.serialNumber AS serialNumber, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.zainItemCategoryDescription ELSE HD.inventoryCategoryDescription END) AS uplItemCategoryCodeDescription, "
                + "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN (upl.uplLineUnitPrice * LN2.deliveredQty) ELSE (HD.unitPriceInPoCurrency * LN2.deliveredQty) END) AS faBookingAmount, "
                + "'SAR' AS currency, "
                + "LN2.tagNumber AS tagNumber, "
                + CapitalizationInvoiceColumns.SELECT_RAW
                + "DCC.isReceived AS isReceived, "
                + "rec.approvedDate AS receiveddate "
                + baseSql
                + " GROUP BY LN2.recordNo"
                + " ORDER BY DCC.recordNo DESC, LN2.recordNo DESC";

        List<String> columns = new ArrayList<>(Arrays.asList(
                "sequenceNo", "requestNo", "poNumber", "poLineNumber", "uplLineNumber",
                "siteId", "linkId", "isd", "region", "siteTypeName", "projectName",
                "description", "quantity", "partNumber", "itemSerializedStatus",
                "serialNumber", "uplItemCategoryCodeDescription", "faBookingAmount",
                "currency", "tagNumber", "isReceived", "receiveddate"
        ));
        columns.addAll(CapitalizationInvoiceColumns.FIELDS);

        List<String> headerNames = new ArrayList<>(Arrays.asList(
                "Sequence No", "Request No", "PO Number", "PO Line", "UPL Line",
                "Site ID", "Link ID", "ISD", "Region", "Site Type", "Project Name",
                "Description", "Quantity", "Part Number", "Item Serialized [Yes/No]",
                "Serial Number", "Category Description", "FA Booking Amount",
                "PO Currency", "TAG Number", "Received", "Received Date"
        ));
        headerNames.addAll(CapitalizationInvoiceColumns.HEADERS);

        File dir = new File(exportDir);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        String storedFileName = "capitalization_report_"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                + "_" + jobId.substring(0, 8) + ".xlsx";
        File outFile = new File(dir, storedFileName);

        try {
            jdbcTemplate.execute("SET SESSION sql_mode=(SELECT REPLACE(@@sql_mode,'ONLY_FULL_GROUP_BY',''))");
        } catch (Exception ignore) {}

        SXSSFWorkbook workbook = new SXSSFWorkbook(500);
        long[] totalRows = {0};
        int[] sheetCount = {0};
        boolean success = false;
        String errorMessage = null;

        try (Connection conn = dataSource.getConnection()) {
            try { conn.setAutoCommit(false); } catch (Exception ignore) {}

            try (PreparedStatement ps = conn.prepareStatement(sql,
                    ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                try { ps.setFetchSize(Integer.MIN_VALUE); } catch (Exception ignore) {}

                int idx = 1;
                for (Object p : params) ps.setObject(idx++, p);

                CellStyle headerStyle = buildHeaderStyle(workbook);
                CellStyle dateCellStyle = workbook.createCellStyle();
                CreationHelper createHelper = workbook.getCreationHelper();
                dateCellStyle.setDataFormat(createHelper.createDataFormat().getFormat("dd-mmm-yyyy"));
                dateCellStyle.setAlignment(HorizontalAlignment.CENTER);
                CellStyle dateTimeCellStyle = workbook.createCellStyle();
                dateTimeCellStyle.setDataFormat(createHelper.createDataFormat().getFormat("dd-mmm-yyyy hh:mm"));
                dateTimeCellStyle.setAlignment(HorizontalAlignment.CENTER);
                CellStyle wholeNumberStyle = buildWholeNumberStyle(workbook);
                CellStyle preciseNumberStyle = buildPreciseNumberStyle(workbook);

                Sheet[] sheetRef = {workbook.createSheet("Capitalization Report")};
                sheetCount[0] = 1;
                writeHeaderRow(sheetRef[0], headerNames, headerStyle);
                int[] rowIdx = {1};
                int[] sequenceNo = {1};

                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (rowIdx[0] > MAX_ROWS_PER_SHEET) {
                            sheetCount[0]++;
                            sheetRef[0] = workbook.createSheet("Capitalization Report (" + sheetCount[0] + ")");
                            writeHeaderRow(sheetRef[0], headerNames, headerStyle);
                            rowIdx[0] = 1;
                        }
                        Row row = sheetRef[0].createRow(rowIdx[0]++);
                        for (int i = 0; i < columns.size(); i++) {
                            String colName = columns.get(i);
                            Cell cell = row.createCell(i);
                            if ("sequenceNo".equals(colName)) {
                                cell.setCellValue(sequenceNo[0]++);
                            } else if ("receiveddate".equals(colName) || "isd".equals(colName)
                                    || CapitalizationInvoiceColumns.DATE_FIELDS.contains(colName)) {
                                Timestamp ts = null;
                                try { ts = rs.getTimestamp(colName); } catch (SQLException ignored) {}
                                if (ts != null) {
                                    cell.setCellType(CellType.NUMERIC);
                                    cell.setCellValue(new java.util.Date(ts.getTime()));
                                    cell.setCellStyle(CapitalizationInvoiceColumns.DATE_FIELDS.contains(colName)
                                            ? dateTimeCellStyle : dateCellStyle);
                                } else {
                                    cell.setBlank();
                                }
                            } else {
                                // Read as the ResultSet's native type so genuinely numeric columns
                                // (quantity, faBookingAmount, poLineNumber, ...) land as real Excel
                                // numbers with accurate, unrounded precision instead of text pulled
                                // via getString() - same "0" / "0.####################" pairing used
                                // by every other report export; see pickNumberStyle.
                                Object raw = null;
                                try { raw = rs.getObject(colName); } catch (SQLException ex) {}
                                if (raw == null) {
                                    cell.setBlank();
                                } else if (raw instanceof Number) {
                                    double d = ((Number) raw).doubleValue();
                                    cell.setCellValue(d);
                                    cell.setCellStyle(pickNumberStyle(d, wholeNumberStyle, preciseNumberStyle));
                                } else {
                                    cell.setCellValue(raw.toString());
                                }
                            }
                        }
                        totalRows[0]++;
                        if (totalRows[0] % PROGRESS_UPDATE_EVERY_N_ROWS == 0) {
                            job.setRowsWritten(totalRows[0]);
                            job.setSheetCount(sheetCount[0]);
                            exportJobRepository.save(job);
                        }
                    }
                }
            }

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            success = true;

        } catch (Exception e) {
            logger.error("Capitalization report export job {} failed", jobId, e);
            errorMessage = e.getMessage();
        } finally {
            workbook.dispose();
        }

        LocalDateTime completedAt = LocalDateTime.now();
        job.setRowsWritten(totalRows[0]);
        job.setSheetCount(sheetCount[0]);
        job.setCompletedAt(completedAt);
        if (success) {
            job.setStatus(ExportJob.STATUS_DONE);
            job.setFileName("CAPITALIZATION_REPORT_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
        } else {
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(errorMessage);
            if (outFile.exists()) {
                outFile.delete();
            }
        }
        exportJobRepository.save(job);
    }
    // ============================================================================
    // Item Code Substitutes Export
    // ============================================================================

    @PostMapping(value = "/reports/getAllItemCodeSubstitutes/export")
    public void exportItemCodeSubstitutes(@RequestBody String req,
                                          HttpServletResponse response) throws IOException {

        JsonObject obj = JsonParser.parseString(req).getAsJsonObject();

        Map<String, String> allowedColumns = new HashMap<>();
        allowedColumns.put("recordno",         "recordNo");
        allowedColumns.put("record_no",        "recordNo");
        allowedColumns.put("recorddatetime",   "recordDateTime");
        allowedColumns.put("record_date_time", "recordDateTime");
        allowedColumns.put("itemcode",         "itemCode");
        allowedColumns.put("relateditemcode",  "relatedItemCode");
        allowedColumns.put("reciprocalflag",   "reciprocalFlag");
        allowedColumns.put("createdby",        "createdBy");
        allowedColumns.put("createddatetime",  "createdDatetime");
        allowedColumns.put("created_datetime", "createdDatetime");
        allowedColumns.put("updatedby",        "updatedBy");
        allowedColumns.put("updateddatetime",  "updatedDateTime");

        StringBuilder whereClause = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();

        Integer recordNo = obj.has("recordNo") && !obj.get("recordNo").isJsonNull()
                ? obj.get("recordNo").getAsInt() : 0;
        if (recordNo != null && recordNo != 0) {
            whereClause.append(" AND recordNo = ?");
            params.add(recordNo);
        }

        String columnName     = obj.has("columnName")     && !obj.get("columnName").isJsonNull()     ? obj.get("columnName").getAsString()     : "";
        String searchQuery    = obj.has("searchQuery")    && !obj.get("searchQuery").isJsonNull()    ? obj.get("searchQuery").getAsString()    : "";
        String searchOperator = obj.has("searchOperator") && !obj.get("searchOperator").isJsonNull() ? obj.get("searchOperator").getAsString() : null;

        if (!columnName.isEmpty() && !searchQuery.isEmpty()) {
            String mapped = allowedColumns.get(columnName.trim().toLowerCase());
            if (mapped != null) {
                QueryFilterBuilder.OperatorAndValues ov = new QueryFilterBuilder.OperatorAndValues();
                ov.operator = (searchOperator != null && !searchOperator.isBlank()) ? searchOperator.trim().toLowerCase() : null;
                ov.values   = Collections.singletonList(searchQuery);
                String fragment = QueryFilterBuilder.buildPredicateFragment(mapped, ov, params);
                if (fragment != null && !fragment.isEmpty()) {
                    whereClause.append(" AND (").append(fragment).append(")");
                }
            }
        }

        if (obj.has("filterBy") && obj.get("filterBy").isJsonObject()) {
            JsonObject filterBy = obj.getAsJsonObject("filterBy");
            for (Map.Entry<String, JsonElement> entry : filterBy.entrySet()) {
                String rawKey = entry.getKey();
                if (rawKey == null) continue;
                String mapped = allowedColumns.get(rawKey.trim().toLowerCase());
                if (mapped == null) continue;
                QueryFilterBuilder.OperatorAndValues ov =
                        QueryFilterBuilder.normalizeOperatorAndValuesFromJson(entry.getValue());
                if (ov.values == null || ov.values.isEmpty()) continue;
                String fragment = QueryFilterBuilder.buildPredicateFragment(mapped, ov, params);
                if (fragment != null && !fragment.isEmpty()) {
                    whereClause.append(" AND (").append(fragment).append(")");
                }
            }
        }

        String sql = "SELECT recordNo, itemCode, relatedItemCode, reciprocalFlag, "
                + "createdBy, createdDatetime, updatedBy, updatedDateTime "
                + "FROM tb_ItemCodeSubstitute " + whereClause + " ORDER BY recordNo DESC";

        List<String> columns = Arrays.asList(
                "recordNo", "itemCode", "relatedItemCode", "reciprocalFlag",
                "createdBy", "createdDatetime", "updatedBy", "updatedDateTime"
        );
        List<String> headers = Arrays.asList(
                "Record No", "Item Code", "Related Item Code", "Reciprocal Flag",
                "Created By", "Created Datetime", "Updated By", "Updated Datetime"
        );

        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename=item_code_substitutes_export.xlsx");

        SXSSFWorkbook workbook = new SXSSFWorkbook(500);
        try (BufferedOutputStream bos = new BufferedOutputStream(response.getOutputStream(), 128 * 1024)) {

            Sheet sheet = workbook.createSheet("ItemCodeSubstitutes");
            Row headerRow = sheet.createRow(0);
            for (int i = 0; i < headers.size(); i++) {
                headerRow.createCell(i).setCellValue(headers.get(i));
            }

            CellStyle dateCellStyle = workbook.createCellStyle();
            CreationHelper createHelper = workbook.getCreationHelper();
            dateCellStyle.setDataFormat(createHelper.createDataFormat().getFormat("dd-mmm-yyyy"));
            dateCellStyle.setAlignment(HorizontalAlignment.CENTER);

            AtomicInteger rowIdx = new AtomicInteger(1);

            // Single call — no duplicate if/else block
            jdbcTemplate.query(sql, params.isEmpty() ? new Object[0] : params.toArray(), (RowCallbackHandler) rs -> {
                Row row = sheet.createRow(rowIdx.getAndIncrement());
                for (int i = 0; i < columns.size(); i++) {
                    String col = columns.get(i);
                    Cell cell  = row.createCell(i);
                    if ("createdDatetime".equals(col) || "updatedDateTime".equals(col)) {
                        Timestamp ts = rs.getTimestamp(col);
                        if (ts != null) {
                            cell.setCellType(CellType.NUMERIC);
                            cell.setCellValue(new java.util.Date(ts.getTime()));
                            cell.setCellStyle(dateCellStyle);
                        } else {
                            cell.setBlank();
                        }
                    } else if ("recordNo".equals(col)) {
                        long rn = rs.getLong(col);
                        cell.setCellValue(rs.wasNull() ? 0 : rn);
                    } else {
                        String val = rs.getString(col);
                        cell.setCellValue(val == null ? "" : val);
                    }
                }
            });

            workbook.write(bos);
            bos.flush();
            response.flushBuffer();

        } catch (Exception e) {
            if (!response.isCommitted()) {
                response.reset();
                response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                response.setContentType("text/plain");
                response.getWriter().write("Excel export failed: " + e.getMessage());
                response.getWriter().flush();
            }
        } finally {
            workbook.dispose();
        }
    }

    // ============================================================================
    // Nested Purchase Orders Export
    // ============================================================================

    // ─── /reports/getNestedPurchaseOrders/export — job-based (start/status/download) ──
    // Converted from a synchronous HttpServletResponse write to the same async job pattern used
    // elsewhere in this controller (RQ: stream-export rollout) - returns a jobId immediately,
    // builds the workbook on a background thread, persists the finished file to disk keyed by
    // jobId. Row/column shape is unchanged (PurchaseOrderExportService.exportToExcel still builds
    // the same flattened, one-row-per-line-item output) - only the filter coverage (date ranges,
    // total* aggregates, via PoFilterBuilder) and delivery mechanism changed.
    @PostMapping(value = "/reports/getNestedPurchaseOrders/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startPurchaseOrdersNestedExport(@RequestBody String req) {
        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType("purchaseOrders");
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);

        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runPurchaseOrdersNestedExportJob(jobId, req)));

        Map<String, String> resp = new HashMap<>();
        resp.put("jobId", jobId);
        return ResponseEntity.accepted().body(resp);
    }

    @GetMapping(value = "/reports/getNestedPurchaseOrders/export/{jobId}/status")
    public ResponseEntity<?> getPurchaseOrdersNestedExportStatus(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        Map<String, Object> resp = new HashMap<>();
        resp.put("jobId", job.getJobId());
        resp.put("status", job.getStatus());
        resp.put("rowsWritten", job.getRowsWritten());
        resp.put("sheetCount", job.getSheetCount());
        resp.put("fileName", job.getFileName());
        resp.put("errorMessage", job.getErrorMessage());
        return ResponseEntity.ok(resp);
    }

    @GetMapping(value = "/reports/getNestedPurchaseOrders/export/{jobId}/download")
    public ResponseEntity<?> downloadPurchaseOrdersNestedExport(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        if (!ExportJob.STATUS_DONE.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Export not ready yet, status=" + job.getStatus());
        }
        File file = new File(job.getFilePath());
        if (!file.exists()) {
            return ResponseEntity.status(HttpStatus.GONE).body("Export file no longer available");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.add("Content-Disposition", "attachment; filename=" + job.getFileName());
        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(file));
    }

    private void runPurchaseOrdersNestedExportJob(String jobId, String req) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("PO export job {} disappeared before it could start", jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        try {
            JsonObject obj = JsonParser.parseString(req).getAsJsonObject();

            Map<String, String> searchableColumns = buildPurchaseOrderSearchableColumns();
            Set<String> numericColumns = buildPurchaseOrderNumericColumns();

            Set<String> controlKeys = new HashSet<>(Arrays.asList(
                    "page", "size", "sort", "filters", "columnName", "searchQuery",
                    "poDateFrom", "poDateTo", "format"
            ));

            JsonObject filtersObj = new JsonObject();
            if (obj.has("filters") && obj.get("filters").isJsonObject()) {
                filtersObj = obj.getAsJsonObject("filters");
            } else {
                for (Map.Entry<String, JsonElement> ent : obj.entrySet()) {
                    String key = ent.getKey();
                    if (controlKeys.contains(key)) continue;
                    JsonElement val = ent.getValue();
                    if (val == null || val.isJsonNull()) continue;
                    if (val.isJsonPrimitive()) filtersObj.add(key, val);
                }
                if (obj.has("columnName") && obj.has("searchQuery")) {
                    String col = safeGetAsString(obj, "columnName");
                    String q   = safeGetAsString(obj, "searchQuery");
                    if (col != null && !col.trim().isEmpty() && q != null && !q.trim().isEmpty()) {
                        filtersObj.add(col, new JsonPrimitive(q));
                    }
                }
            }

            // Flat copy for PoFilterBuilder's date-range/aggregate-restriction helpers (Stage A/E) -
            // createdDateStart/End, approvedDateStart/End, and the 7 total* aggregate filters had no
            // export-side equivalent at all before this; the plain-field matching above (poNumber,
            // projectName, etc via searchableColumns) is untouched and unaffected.
            Map<String, String> flatFilters = new HashMap<>();
            for (Map.Entry<String, JsonElement> entry : filtersObj.entrySet()) {
                JsonElement val = entry.getValue();
                if (val != null && !val.isJsonNull()) {
                    flatFilters.put(entry.getKey(), val.getAsString());
                }
            }

            StringBuilder whereFrag = new StringBuilder();
            List<Object> params = new ArrayList<>();

            for (Map.Entry<String, JsonElement> entry : filtersObj.entrySet()) {
                String columnKey = entry.getKey();
                if (!searchableColumns.containsKey(columnKey)) continue;
                String rawValue = entry.getValue().getAsString();
                if (rawValue == null) continue;
                rawValue = rawValue.trim();
                if (rawValue.isEmpty()) continue;

                String sqlCol = searchableColumns.get(columnKey);
                if (rawValue.contains(",")) {
                    String[] tokens = Arrays.stream(rawValue.split(","))
                            .map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
                    if (tokens.length == 0) continue;
                    if (numericColumns.contains(columnKey)) {
                        whereFrag.append(" AND ").append(sqlCol).append(" IN (")
                                .append(String.join(",", Collections.nCopies(tokens.length, "?"))).append(") ");
                        for (String t : tokens) params.add(t);
                    } else {
                        whereFrag.append(" AND (");
                        for (int i = 0; i < tokens.length; i++) {
                            if (i > 0) whereFrag.append(" OR ");
                            whereFrag.append("LOWER(").append(sqlCol).append(") LIKE LOWER(?)");
                            params.add("%" + tokens[i] + "%");
                        }
                        whereFrag.append(") ");
                    }
                } else {
                    if (numericColumns.contains(columnKey)) {
                        whereFrag.append(" AND ").append(sqlCol).append(" = ? ");
                        params.add(rawValue);
                    } else {
                        whereFrag.append(" AND LOWER(").append(sqlCol).append(") LIKE LOWER(?) ");
                        params.add("%" + rawValue + "%");
                    }
                }
            }

            // Explicit, dedicated vendor scoping - not routed through the generic searchableColumns
            // loop above, so it can never be silently dropped or reshaped by future changes to that
            // shared map. "0" is this codebase's established sentinel for "no vendor restriction"
            // (see getNestedPurchaseOrders), used by AMU-side callers that omit supplierId entirely
            // or pass "0" deliberately; a vendor session always supplies its own real vendor number.
            String supplierId = obj.has("supplierId") && !obj.get("supplierId").isJsonNull()
                    ? obj.get("supplierId").getAsString().trim() : "0";
            if (!supplierId.isEmpty() && !"0".equals(supplierId)) {
                whereFrag.append(" AND PO.vendorNumber = ?");
                params.add(supplierId);
            }

            whereFrag.append(PoFilterBuilder.buildDateRangeClause(flatFilters, params));
            whereFrag.append(PoFilterBuilder.buildAggregateRestriction(flatFilters, params));

            String poDateFrom = obj.has("poDateFrom") ? convertToSqlDate(safeGetAsString(obj, "poDateFrom")) : "";
            String poDateTo   = obj.has("poDateTo")   ? convertToSqlDate(safeGetAsString(obj, "poDateTo"))   : "";
            if (!poDateFrom.isEmpty() && !poDateTo.isEmpty()) {
                whereFrag.append(" AND DATE(PO.poDate) BETWEEN ? AND ? ");
                params.add(poDateFrom); params.add(poDateTo);
            } else if (!poDateFrom.isEmpty()) {
                whereFrag.append(" AND DATE(PO.poDate) >= ? ");
                params.add(poDateFrom);
            } else if (!poDateTo.isEmpty()) {
                whereFrag.append(" AND DATE(PO.poDate) <= ? ");
                params.add(poDateTo);
            }

            String countSql = "SELECT COUNT(*) FROM tb_PurchaseOrder PO WHERE 1=1 " + whereFrag;
            Integer totalRecords = jdbcTemplate.queryForObject(countSql, params.toArray(), Integer.class);
            if (totalRecords != null && totalRecords > MAX_PO_EXPORT_RECORDS) {
                logger.warn("PO export job {} would return {} records, exceeding limit of {}",
                        jobId, totalRecords, MAX_PO_EXPORT_RECORDS);
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage(String.format(
                        "Export would return %d records. Maximum allowed is %d. Please add more filters.",
                        totalRecords, MAX_PO_EXPORT_RECORDS));
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }

            File dir = new File(exportDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String storedFileName = "purchase_orders_export_"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + "_" + jobId.substring(0, 8) + ".xlsx";
            File outFile = new File(dir, storedFileName);

            exportService.exportToExcel(whereFrag.toString(), params, outFile, null, null,
                    rowsWritten -> {
                        job.setRowsWritten(rowsWritten);
                        exportJobRepository.save(job);
                    });

            LocalDateTime completedAt = LocalDateTime.now();
            job.setStatus(ExportJob.STATUS_DONE);
            String filterTag = flatFilters.isEmpty() ? "" : "_FILTERED";
            job.setFileName("PURCHASE_ORDERS" + filterTag + "_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
            job.setSheetCount(1);
            job.setCompletedAt(completedAt);
            exportJobRepository.save(job);
            logger.info("PO export job {} complete — {} rows", jobId, job.getRowsWritten());

        } catch (Exception ex) {
            logger.error("PO export job {} failed", jobId, ex);
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(ex.getMessage());
            job.setCompletedAt(LocalDateTime.now());
            exportJobRepository.save(job);
        }
    }

    // ============================================================================
    // Purchase Order Export Helper Methods
    // ============================================================================

    private Map<String, String> buildPurchaseOrderSearchableColumns() {
        Map<String, String> map = new HashMap<>();
        String[] fields = {
                "recordNo", "poNumber", "typeLookUpCode", "blanketTotalAmount", "releaseNum", "lineNumber",
                "prNum", "projectName", "newProjectName", "lineCancelFlag", "cancelReason", "itemPartNumber",
                "prSubAllow", "countryOfOrigin", "poOrderQuantity", "poQtyNew", "quantityReceived",
                "quantityDueOld", "quantityDueNew", "quantityBilled", "currencyCode", "unitPriceInPoCurrency",
                "unitPriceInSAR", "linePriceInPoCurrency", "linePriceInSAR", "amountReceived", "amountDue",
                "amountDueNew", "amountBilled", "poLineDescription", "organizationName", "organizationCode",
                "subInventoryCode", "receiptRouting", "authorisationStatus", "poClosureStatus", "departmentName",
                "businessOwner", "poLineType", "acceptanceType", "costCenter", "chargeAccount", "serialControl",
                "vendorSerialNumberYN", "itemType", "itemCategoryInventory", "inventoryCategoryDescription",
                "itemCategoryFA", "FACategoryDescription", "itemCategoryPurchasing", "PurchasingCategoryDescription",
                "vendorName", "vendorNumber", "approvedDate", "createdDate", "createdBy", "createdByName",
                "descopedLinePriceInPoCurrency", "newLinePriceInPoCurrency", "descopeQty", "poDate"
        };
        for (String field : fields) {
            map.put(field, "PO." + field);
        }
        // Common API aliases / column name variants
        // Note: "supplierId" is intentionally NOT mapped here - it's handled by a dedicated,
        // explicit scoping check in runPurchaseOrdersNestedExportJob instead, so vendor scoping
        // can never be silently dropped or reshaped by future changes to this generic map.
        map.put("currency",                        "PO.currencyCode");
        map.put("releaseNumber",                   "PO.releaseNum");
        map.put("authorizationStatus",             "PO.authorisationStatus");
        map.put("subinventoryCode",                "PO.subInventoryCode");
        map.put("pnSubAllow",                      "PO.prSubAllow");
        map.put("itemCategoryFa",                  "PO.itemCategoryFA");
        map.put("faCategoryDescription",           "PO.FACategoryDescription");
        map.put("purchasingCategoryDescription",   "PO.PurchasingCategoryDescription");
        map.put("vendorSerialNumberYn",            "PO.vendorSerialNumberYN");
        return map;
    }

    private Set<String> buildPurchaseOrderNumericColumns() {
        return new HashSet<>(Arrays.asList(
                "recordNo", "lineNumber", "vendorNumber", "supplierId", "poNumber", "blanketTotalAmount",
                "poOrderQuantity", "poQtyNew", "quantityReceived", "quantityDueOld", "quantityDueNew",
                "quantityBilled", "unitPriceInPoCurrency", "unitPriceInSAR", "linePriceInPoCurrency",
                "linePriceInSAR", "amountReceived", "amountDue", "amountDueNew", "amountBilled",
                "descopedLinePriceInPoCurrency", "newLinePriceInPoCurrency", "createdBy", "descopeQty"
        ));
    }

    // ============================================================================
    // Acceptance Report Helper Methods
    // ============================================================================

    private Map<String, String> buildSearchableColumns() {
        Map<String, String> map = new HashMap<>();
        map.put("requestId",                      "DCC.recordNo");
        map.put("requestStatus",                  "DCC.status");
        map.put("isReceived",                     "DCC.isReceived");
        map.put("acceptanceType",                 "DCC.acceptanceType");
        map.put("poNumber",                       "DCC.poNumber");
        map.put("poLineNumber",                   "LN2.lineNumber");
        map.put("poPartNumber",                   "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.poLineItemCode ELSE HD.itemPartNumber END)");
        map.put("poLineDescription",              "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.poLineDescription ELSE HD.poLineDescription END)");
        map.put("poItemSerializedStatus",         "(CASE WHEN HD.serialControl = 'NO CONTROL' THEN 'NO' ELSE 'YES' END)");
        map.put("dccLnRecordNo",                  "LN2.recordNo");
        map.put("siteId",                         "LN2.locationName");
        map.put("siteTypeName",                   "siteType.siteTypeName");
        map.put("inServiceDate",                  "DATE_FORMAT(CAST(LN2.dateInService AS DATE),'%e-%b-%Y')");
        map.put("region",                         "rg.regionName");
        map.put("typeLookUpCode",                 "HD.typeLookUpCode");
        map.put("releaseNumber",                  "HD.releaseNum");
        map.put("dccProjectName",                 "HD.newProjectName");
        map.put("newProjectName",                 "HD.newProjectName");
        map.put("uplLineNumber",                  "LN2.uplLineNumber");
        map.put("uplPartNumber",                  "upl.uplLineItemCode");
        map.put("uplItemDescription",             "upl.uplLineDescription");
        map.put("actualPartNumber",               "LN2.actualItemCode");
        map.put("uplItemSerializedStatus",        "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.uplItemSerialized ELSE HD.vendorSerialNumberYN END)");
        map.put("serialNumber",                   "LN2.serialNumber");
        map.put("uplItemCategoryCode",            "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.zainItemCategoryCode ELSE HD.itemCategoryInventory END)");
        map.put("uplItemCategoryCodeDescription", "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.zainItemCategoryDescription ELSE HD.inventoryCategoryDescription END)");
        map.put("unitPrice",                      "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.poLineUnitPrice ELSE HD.unitPriceInPoCurrency END)");
        map.put("acceptanceUplQty",               "LN2.deliveredQty");
        map.put("acceptancePoQty",                "LN2.poAcceptanceQty");
        map.put("totalAcceptanceAmount",          "((CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.uplLineUnitPrice ELSE HD.unitPriceInPoCurrency END) * LN2.deliveredQty)");
        map.put("vendorName",                     "HD.vendorName");
        map.put("recordNo",                       "DCC.recordNo");
        map.put("tagNumber",                      "LN2.tagNumber");
        map.put("linkId",                         "LN2.linkId");
        map.put("activeOrPassive",                "(CASE WHEN LENGTH(LN2.uplLineNumber) > 0 THEN upl.activeOrPassive ELSE HD.activeOrPassive END)");
        map.put("createdDate",                    "DATE_FORMAT(CAST(DCC.createdDate AS DATE),'%e-%b-%Y')");
        map.put("approvalDate",                   "DATE_FORMAT(CAST(DCC.approvedDate AS DATE),'%e-%b-%Y')");
        map.put(ReceivedDateColumn.FIELD,         ReceivedDateColumn.DISPLAY);
        map.put("scopeOfWork",                    "LN2.scopeOfWork");
        // Invoice columns, matched the same way as on the grid (ReportsController#acceptanceReceivingRequestReport)
        map.putAll(CapitalizationInvoiceColumns.searchableColumns());
        return map;
    }

    private Set<String> buildNumericColumns() {
        return new HashSet<>(Arrays.asList(
                "requestId", "poLineNumber", "uplLineNumber", "dccLnRecordNo",
                "acceptanceUplQty", "acceptancePoQty", "unitPrice", "totalAcceptanceAmount", "recordNo"
        ));
    }

    private void buildWhereClause(JsonObject obj,
                                  String poNumber,
                                  String columnName,
                                  String searchQuery,
                                  Map<String, String> searchableColumns,
                                  Set<String> numericColumns,
                                  StringBuilder where,
                                  List<Object> params) {
        if (!"0".equalsIgnoreCase(poNumber)) {
            where.append(" AND DCC.poNumber = ?");
            params.add(poNumber);
        }
        if (!columnName.isEmpty() && !searchQuery.isEmpty()) {
            String sqlCol = searchableColumns.get(columnName);
            if (sqlCol != null) {
                appendCondition(where, params, sqlCol, columnName, searchQuery, numericColumns);
            }
        }
        if (obj.has("filterBy") && obj.get("filterBy").isJsonObject()) {
            JsonObject filterBy = obj.getAsJsonObject("filterBy");
            for (Map.Entry<String, JsonElement> entry : filterBy.entrySet()) {
                String col    = entry.getKey();
                String sqlCol = searchableColumns.get(col);
                if (sqlCol == null) continue;
                String val = entry.getValue().getAsString().trim();
                if (val.isEmpty()) continue;
                appendCondition(where, params, sqlCol, col, val, numericColumns);
            }

            // Date range filters - createdDate / approvalDate, against the raw DCC.createdDate /
            // DCC.approvedDate columns (mirrors the same block in ReportsController's fetch
            // endpoint, so export respects the same date range as the on-screen grid).
            try {
                java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("dd-MMM-yyyy", java.util.Locale.ENGLISH);
                if (filterBy.has("createdDateStart") && !filterBy.get("createdDateStart").getAsString().trim().isEmpty()) {
                    java.util.Date d = sdf.parse(filterBy.get("createdDateStart").getAsString().trim());
                    where.append(" AND DCC.createdDate >= ?");
                    params.add(new java.sql.Date(d.getTime()));
                }
                if (filterBy.has("createdDateEnd") && !filterBy.get("createdDateEnd").getAsString().trim().isEmpty()) {
                    java.util.Date d = sdf.parse(filterBy.get("createdDateEnd").getAsString().trim());
                    where.append(" AND DCC.createdDate <= ?");
                    params.add(new java.sql.Date(d.getTime()));
                }
                if (filterBy.has("approvalDateStart") && !filterBy.get("approvalDateStart").getAsString().trim().isEmpty()) {
                    java.util.Date d = sdf.parse(filterBy.get("approvalDateStart").getAsString().trim());
                    where.append(" AND DCC.approvedDate >= ?");
                    params.add(new java.sql.Date(d.getTime()));
                }
                if (filterBy.has("approvalDateEnd") && !filterBy.get("approvalDateEnd").getAsString().trim().isEmpty()) {
                    java.util.Date d = sdf.parse(filterBy.get("approvalDateEnd").getAsString().trim());
                    where.append(" AND DCC.approvedDate <= ?");
                    params.add(new java.sql.Date(d.getTime()));
                }
            } catch (Exception e) {
                // ignore malformed date range filters, same defensive style as ReportsController
            }

            // Invoice Submission / Last Invoice Update date ranges ({field}Start / {field}End), as on the grid
            where.append(CapitalizationInvoiceColumns.dateRanges(
                    k -> filterBy.has(k) && !filterBy.get(k).isJsonNull() ? filterBy.get(k).getAsString() : null,
                    params));
            // Received Date range, as on the grid
            where.append(ReceivedDateColumn.dateRange(
                    k -> filterBy.has(k) && !filterBy.get(k).isJsonNull() ? filterBy.get(k).getAsString() : null,
                    params));
        }
    }

    private void appendCondition(StringBuilder where,
                                 List<Object> params,
                                 String sqlCol,
                                 String columnKey,
                                 String value,
                                 Set<String> numericColumns) {
        if (numericColumns.contains(columnKey)) {
            if (value.contains(",")) {
                String[] vals = value.split(",");
                where.append(" AND ").append(sqlCol)
                        .append(" IN (")
                        .append(String.join(",", Collections.nCopies(vals.length, "?")))
                        .append(")");
                for (String v : vals) params.add(v.trim());
            } else {
                where.append(" AND ").append(sqlCol).append(" = ?");
                params.add(value.trim());
            }
        } else {
            where.append(" AND ").append(sqlCol).append(" LIKE ?");
            params.add("%" + value.trim() + "%");
        }
    }

    // HD is joined on lineNumber too (not poNumber alone) - a PO with N lines was otherwise fanning
    // every acceptance line out to all N of that PO's rows before the GROUP BY could collapse it
    // back down (~10.6x on average, confirmed via EXPLAIN ANALYZE). AR is deduped to its latest row
    // per DCC (same pattern exportCapitalizationReport already uses) since a DCC having multiple
    // approval-request rows was fanning this join out too (~1.52x).
    private String buildBaseFrom() {
        return " FROM tb_DCC DCC "
                + "JOIN tb_DCC_LN LN2 ON DCC.recordNo = LN2.dccId "
                + "JOIN tb_PurchaseOrder HD ON DCC.poNumber = HD.poNumber AND HD.lineNumber = LN2.lineNumber "
                + "JOIN ( "
                + "    SELECT acceptanceRequestRecordNo, MAX(recordNo) AS recordNo "
                + "    FROM tb_Category_Approval_Requests "
                + "    GROUP BY acceptanceRequestRecordNo "
                + ") AR_latest ON DCC.recordNo = AR_latest.acceptanceRequestRecordNo "
                + "JOIN tb_Category_Approval_Requests AR ON AR.recordNo = AR_latest.recordNo "
                + "LEFT JOIN tb_PurchaseOrderUPL upl "
                + "    ON DCC.poNumber = upl.poNumber "
                + "    AND LN2.uplLineNumber = upl.uplLine "
                + "    AND upl.poLineNumber = LN2.lineNumber "
                + "    AND upl.status = 'ACTIVE' "
                + "LEFT JOIN tb_Site site "
                + "    ON LN2.locationName COLLATE utf8mb4_general_ci = site.siteId COLLATE utf8mb4_general_ci "
                + "LEFT JOIN tb_Site_Type siteType "
                + "    ON site.siteTypeId COLLATE utf8mb4_general_ci = siteType.recordNo COLLATE utf8mb4_general_ci "
                + "LEFT JOIN tb_Region rg "
                + "    ON site.regionId COLLATE utf8mb4_general_ci = rg.recordNo COLLATE utf8mb4_general_ci "
                + CapitalizationInvoiceColumns.JOIN
                + ReceivedDateColumn.JOIN
                + " WHERE (0 <> (CASE WHEN LENGTH(LN2.uplLineNumber) > 0 "
                + "   THEN (LN2.uplLineNumber = upl.uplLine AND upl.poLineNumber = LN2.lineNumber AND upl.poNumber = DCC.poNumber) "
                + "   ELSE (HD.lineNumber = LN2.lineNumber AND HD.poNumber = DCC.poNumber) END))";
    }

    private List<String> buildHeaders() {
        List<String> headers = new ArrayList<>(Arrays.asList(
                "Request No",                    "Request Status",                 "Received",
                "Acceptance Type",
                "PO Type",                       "PO Number",                      "Release Number",
                "PO Line Number",                "PO Part Number",                 "PO Line Description",
                "PO Item Serialized Status",     "Currency",                       "PO Line Unit Price",
                "Site ID",                       "Region",                         "Site Type",
                "Project Name",                  "In Service Date",                "UPL Line Number",
                "UPL Part Number",               "UPL Item Description",           "Actual Part Number",
                "UPL Item Serialized Status",    "Serial Number",                  "Tag Number",
                "Link ID",                       "Active / Passive",               "Item Category Code",
                "Item Category Description",     "UPL Line Unit Price",            "Acceptance UPL Qty",
                "Acceptance PO Qty",             "Total Acceptance Amount",        "Vendor Name",
                "Created Date",                  "Approval Date",                  ReceivedDateColumn.HEADER,
                "Scope of Work"
        ));
        headers.addAll(CapitalizationInvoiceColumns.HEADERS);
        return headers;
    }

    private List<String> buildFields() {
        List<String> fields = new ArrayList<>(Arrays.asList(
                "requestId",                     "requestStatus",                  "isReceived",
                "acceptanceType",
                "typeLookUpCode",                "poNumber",                       "releaseNumber",
                "poLineNumber",                  "poPartNumber",                   "poLineDescription",
                "poItemSerializedStatus",        "currency",                       "unitPrice",
                "siteId",                        "region",                         "siteTypeName",
                "newProjectName",                "inServiceDate",                  "uplLineNumber",
                "uplPartNumber",                 "uplItemDescription",             "actualPartNumber",
                "uplItemSerializedStatus",       "serialNumber",                   "tagNumber",
                "linkId",                        "activeOrPassive",                "uplItemCategoryCode",
                "uplItemCategoryCodeDescription","uplLineUnitPrice",               "acceptanceUplQty",
                "acceptancePoQty",               "totalAcceptanceAmount",          "vendorName",
                "createdDate",                   "approvalDate",                   ReceivedDateColumn.FIELD,
                "scopeOfWork"
        ));
        fields.addAll(CapitalizationInvoiceColumns.FIELDS);
        return fields;
    }

    private CellStyle buildHeaderStyle(SXSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setBorderBottom(BorderStyle.THIN);
        style.setAlignment(HorizontalAlignment.CENTER);
        return style;
    }

    /** Whole-number cell style: plain "0", no decimal point at all. Excel's format engine
     *  renders a literal "." unconditionally whenever a format section contains one, even if
     *  every placeholder after it is an empty "#" - so a fractional-capable format alone would
     *  print whole numbers like 3 as "3." with a trailing dot. Verified directly against
     *  SheetJS's ssf (the reference implementation of Excel's number-format spec): "0.##" and
     *  "#,##0.##" both render 3 as "3.". Use this style whenever the value has no fractional
     *  part; see pickNumberStyle. */
    private CellStyle buildWholeNumberStyle(SXSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        style.setDataFormat(workbook.createDataFormat().getFormat("0"));
        return style;
    }

    /** Fractional-value cell style: full precision, no rounding. The previous single style used
     *  here ("#,##0.##") only allowed 2 digits after the decimal point, silently rounding a
     *  value like 282.449 to 282.45 on display - this format allows up to 20 significant
     *  fractional digits (more than a double can meaningfully hold) so the displayed value
     *  always matches what's stored, unrounded. Use this style only for genuinely fractional
     *  values; see pickNumberStyle. */
    private CellStyle buildPreciseNumberStyle(SXSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        style.setDataFormat(workbook.createDataFormat().getFormat("0.####################"));
        return style;
    }

    /** Picks between the whole-number and full-precision styles based on whether this specific
     *  value actually has a fractional part, so the cell always displays exactly what's stored:
     *  an integer shows with no decimal point, and a fractional value shows in full. */
    private CellStyle pickNumberStyle(double value, CellStyle wholeStyle, CellStyle preciseStyle) {
        boolean isWhole = !Double.isNaN(value) && !Double.isInfinite(value) && value == Math.rint(value);
        return isWhole ? wholeStyle : preciseStyle;
    }

    // ============================================================================
    // Unified Price List Export — job-based (start/status/download)
    // ============================================================================
    // Mirrors the acceptance-report export trio above: returns a jobId immediately, builds the
    // workbook on a background thread, and persists the finished file to disk keyed by jobId.
    // A genuinely distinct route from the fetch endpoints (/reports/getAllCreatedUPLs, /filterUPLs)
    // - those were previously "reused" for export only via trailing-slash URL variants.
    // Filter-building reuses UplFilterBuilder (the same builder /filterUPLs now calls), so a fix
    // or added column there applies to both fetch and export at once.

    private static final String[] UPL_EXPORT_HEADERS = {
            "Record No", "Created Date", "Vendor", "Manufacturer", "Country Of Origin", "Project Name",
            "PO Type", "Release Number", "PO Number", "PO Line Number", "UPL Line", "PO Line Item Type",
            "PO Line Item Code", "PO Line Description", "UPL Line Item Type", "UPL Line Item Code",
            "UPL Line Description", "Zain Item Category Code", "Zain Item Category Description",
            "Serialized", "Active Or Passive", "UOM", "Currency", "PO Line Quantity", "PO Line Unit Price",
            "UPL Line Quantity", "UPL Line Unit Price", "Substitute Item Code", "Remarks", "Created By",
            "Updated By", "Updated Date"
    };

    private static final String UPL_EXPORT_SELECT_SQL =
            "SELECT UPL.recordNo, UPL.recordDatetime, UPL.vendor, UPL.manufacturer, UPL.countryOfOrigin, UPL.projectName, "
            + "UPL.poType, UPL.releaseNumber, UPL.poNumber, UPL.poLineNumber, UPL.uplLine, UPL.poLineItemType, UPL.poLineItemCode, "
            + "UPL.poLineDescription, UPL.uplLineItemType, UPL.uplLineItemCode, UPL.uplLineDescription, UPL.zainItemCategoryCode, "
            + "UPL.zainItemCategoryDescription, UPL.uplItemSerialized, UPL.activeOrPassive, UPL.uom, UPL.currency, "
            + "UPL.poLineQuantity, UPL.poLineUnitPrice, UPL.uplLineQuantity, UPL.uplLineUnitPrice, UPL.substituteItemCode, "
            + "UPL.remarks, UPL.createdByName, UPL.uplModifiedBy AS updatedByName, UPL.uplModifiedDate AS updatedDatetime "
            + "FROM tb_PurchaseOrderUPL UPL";

    // Column order matching UPL_EXPORT_HEADERS, keyed by the result map's column names (as
    // returned by JdbcTemplate.queryForList, i.e. the SELECT list's own names/aliases above).
    private static final String[] UPL_EXPORT_ROW_KEYS = {
            "recordNo", "recordDatetime", "vendor", "manufacturer", "countryOfOrigin", "projectName",
            "poType", "releaseNumber", "poNumber", "poLineNumber", "uplLine", "poLineItemType",
            "poLineItemCode", "poLineDescription", "uplLineItemType", "uplLineItemCode",
            "uplLineDescription", "zainItemCategoryCode", "zainItemCategoryDescription",
            "uplItemSerialized", "activeOrPassive", "uom", "currency", "poLineQuantity", "poLineUnitPrice",
            "uplLineQuantity", "uplLineUnitPrice", "substituteItemCode", "remarks", "createdByName",
            "updatedByName", "updatedDatetime"
    };

    @PostMapping(value = "/reports/getAllCreatedUPLs/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startUplExport(@RequestBody(required = false) Map<String, String> filters) {
        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType("unifiedPriceList");
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);

        Map<String, String> effectiveFilters = filters != null ? filters : new HashMap<>();
        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runUplExportJob(jobId, effectiveFilters)));

        Map<String, String> resp = new HashMap<>();
        resp.put("jobId", jobId);
        return ResponseEntity.accepted().body(resp);
    }

    @GetMapping(value = "/reports/getAllCreatedUPLs/export/{jobId}/status")
    public ResponseEntity<?> getUplExportStatus(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        Map<String, Object> resp = new HashMap<>();
        resp.put("jobId", job.getJobId());
        resp.put("status", job.getStatus());
        resp.put("rowsWritten", job.getRowsWritten());
        resp.put("sheetCount", job.getSheetCount());
        resp.put("fileName", job.getFileName());
        resp.put("errorMessage", job.getErrorMessage());
        return ResponseEntity.ok(resp);
    }

    @GetMapping(value = "/reports/getAllCreatedUPLs/export/{jobId}/download")
    public ResponseEntity<?> downloadUplExport(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        if (!ExportJob.STATUS_DONE.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Export not ready yet, status=" + job.getStatus());
        }
        File file = new File(job.getFilePath());
        if (!file.exists()) {
            return ResponseEntity.status(HttpStatus.GONE).body("Export file no longer available");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.add("Content-Disposition", "attachment; filename=" + job.getFileName());
        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(file));
    }

    private void runUplExportJob(String jobId, Map<String, String> filters) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("UPL export job {} disappeared before it could start", jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        try {
            List<Object> params = new ArrayList<>();
            String whereClause = " WHERE 1=1 AND UPL.status = 'ACTIVE'" + UplFilterBuilder.buildWhereClause(filters, params);

            String countSql = "SELECT COUNT(*) FROM tb_PurchaseOrderUPL UPL" + whereClause;
            int totalRecords = jdbcTemplate.queryForObject(countSql, params.toArray(), Integer.class);

            if (totalRecords > MAX_UPL_EXPORT_RECORDS) {
                logger.warn("UPL export job {} would return {} records, exceeding limit of {}",
                        jobId, totalRecords, MAX_UPL_EXPORT_RECORDS);
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage(String.format(
                        "Export would return %d records. Maximum allowed is %d. Please add more filters.",
                        totalRecords, MAX_UPL_EXPORT_RECORDS));
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }

            String sql = UPL_EXPORT_SELECT_SQL + whereClause + " ORDER BY UPL.recordNo DESC";
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, params.toArray());

            if (rows.isEmpty()) {
                logger.warn("No data found for UPL export job {} with given filters", jobId);
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage("No data found matching the specified filters.");
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }

            File dir = new File(exportDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String storedFileName = "unified_price_list_export_"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + "_" + jobId.substring(0, 8) + ".xlsx";
            File outFile = new File(dir, storedFileName);

            int sheetCount = buildUplExcelToFile(rows, outFile, job);

            LocalDateTime completedAt = LocalDateTime.now();
            job.setStatus(ExportJob.STATUS_DONE);
            String filterTag = filters != null && !filters.isEmpty() ? "_FILTERED" : "";
            job.setFileName("UNIFIED_PRICE_LIST" + filterTag + "_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
            job.setRowsWritten(rows.size());
            job.setSheetCount(sheetCount);
            job.setCompletedAt(completedAt);
            exportJobRepository.save(job);
            logger.info("UPL export job {} complete — {} rows, {} sheet(s)", jobId, rows.size(), sheetCount);

        } catch (Exception ex) {
            logger.error("UPL export job {} failed", jobId, ex);
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(ex.getMessage());
            job.setCompletedAt(LocalDateTime.now());
            exportJobRepository.save(job);
        }
    }

    private String uplSheetName(int sheetNumber) {
        return sheetNumber == 1 ? "Unified Price List" : "Unified Price List (" + sheetNumber + ")";
    }

    private int buildUplExcelToFile(List<Map<String, Object>> rows, File outFile, ExportJob job) throws IOException {
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(DEFAULT_FETCH_SIZE)) {
            CellStyle headerStyle = workbook.createCellStyle();
            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.BLACK.getIndex());
            headerStyle.setFont(headerFont);

            int sheetCount = 1;
            Sheet sheet = workbook.createSheet(uplSheetName(sheetCount));
            writeUplHeaderRow(sheet, headerStyle);

            int rowNum = 1;
            long written = 0;
            for (Map<String, Object> rowData : rows) {
                if (rowNum > MAX_ROWS_PER_SHEET) {
                    sheetCount++;
                    sheet = workbook.createSheet(uplSheetName(sheetCount));
                    writeUplHeaderRow(sheet, headerStyle);
                    rowNum = 1;
                }

                Row row = sheet.createRow(rowNum++);
                for (int col = 0; col < UPL_EXPORT_ROW_KEYS.length; col++) {
                    Object value = rowData.get(UPL_EXPORT_ROW_KEYS[col]);
                    Cell cell = row.createCell(col);
                    if (value == null) {
                        cell.setCellValue("");
                    } else if (value instanceof Number) {
                        cell.setCellValue(((Number) value).doubleValue());
                    } else {
                        cell.setCellValue(value.toString());
                    }
                }

                written++;
                if (written % PROGRESS_UPDATE_EVERY_N_ROWS == 0) {
                    job.setRowsWritten(written);
                    job.setSheetCount(sheetCount);
                    exportJobRepository.save(job);
                }
            }

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            workbook.dispose();
            return sheetCount;
        }
    }

    private void writeUplHeaderRow(Sheet sheet, CellStyle headerStyle) {
        Row headerRow = sheet.createRow(0);
        for (int i = 0; i < UPL_EXPORT_HEADERS.length; i++) {
            Cell cell = headerRow.createCell(i);
            cell.setCellValue(UPL_EXPORT_HEADERS[i]);
            cell.setCellStyle(headerStyle);
        }
    }

    // ============================================================================
    // UPL Change Request (Approval) Export — job-based (start/status/download)
    // ============================================================================
    // Exports exactly what the "UPL Approval" page (/uplMassiveApproval) shows: the change
    // requests currently assigned to this approver (UplChangeRequestService.findAssignedToApprover
    // - the same call the grid's "assigned-to-me" fetch makes), so what's on screen is what gets
    // exported. This dataset is inherently small (open approvals, not a historical table), but
    // uses the same job-based start/status/download shape as every other export in this app so
    // the frontend's download tray/progress polling works identically everywhere.

    private static final String[] UPL_CHANGE_REQUEST_EXPORT_HEADERS = {
            "Record ID", "Type", "UPL Line ID", "PO Number", "PO Line", "UPL Line", "Level",
            "Field", "Old Value", "New Value", "Requested By", "Requested At"
    };

    // Mirrors UPLApprovalGrid.js's FIELD_LABELS so the exported "Field" column reads the same way
    // the grid's own "Change" detail dialog does.
    private static final Map<String, String> UPL_CHANGE_FIELD_LABELS = new LinkedHashMap<>();
    static {
        UPL_CHANGE_FIELD_LABELS.put("activeOrPassive", "Active/Passive");
        UPL_CHANGE_FIELD_LABELS.put("uplItemSerialized", "Serialized");
        UPL_CHANGE_FIELD_LABELS.put("uplLineUnitPrice", "UPL Unit Price");
        UPL_CHANGE_FIELD_LABELS.put("uplLineQuantity", "UPL Line Qty");
        UPL_CHANGE_FIELD_LABELS.put("uplLineDescription", "UPL Line Description");
        UPL_CHANGE_FIELD_LABELS.put("projectName", "Project Name");
        UPL_CHANGE_FIELD_LABELS.put("uplLineItemCode", "UPL Line-Item Code");
        // Wording below matches UPL_CREATE_FIELD_LABELS below exactly, so a field reads
        // identically whether shown as part of a new line or an edited field on an existing one.
        UPL_CHANGE_FIELD_LABELS.put("vendor", "Vendor");
        UPL_CHANGE_FIELD_LABELS.put("manufacturer", "Manufacturer");
        UPL_CHANGE_FIELD_LABELS.put("countryOfOrigin", "Country of Origin");
        UPL_CHANGE_FIELD_LABELS.put("poType", "PO Type");
        UPL_CHANGE_FIELD_LABELS.put("releaseNumber", "Release Number");
        UPL_CHANGE_FIELD_LABELS.put("poLineItemType", "PO Line Item Type");
        UPL_CHANGE_FIELD_LABELS.put("poLineItemCode", "PO Line Item Code");
        UPL_CHANGE_FIELD_LABELS.put("poLineDescription", "PO Line Description");
        UPL_CHANGE_FIELD_LABELS.put("uplLineItemType", "UPL Item Type");
        UPL_CHANGE_FIELD_LABELS.put("zainItemCategoryCode", "Zain Item Category Code");
        UPL_CHANGE_FIELD_LABELS.put("zainItemCategoryDescription", "Zain Item Category Description");
        UPL_CHANGE_FIELD_LABELS.put("uom", "UOM");
        UPL_CHANGE_FIELD_LABELS.put("currency", "Currency");
        UPL_CHANGE_FIELD_LABELS.put("poLineQuantity", "PO Line Quantity");
        UPL_CHANGE_FIELD_LABELS.put("poLineUnitPrice", "PO Line Unit Price");
        UPL_CHANGE_FIELD_LABELS.put("substituteItemCode", "Substitute Item Code");
        UPL_CHANGE_FIELD_LABELS.put("remarks", "Remarks");
    }

    // Labels for the fuller field set enrichWithUplLineDetails attaches for CREATE requests under
    // "newLineDetails" (UplChangeRequestService#buildNewLineDetails) - a superset of
    // UPL_CHANGE_FIELD_LABELS above since a brand new line has no "changed field" to restrict to.
    private static final Map<String, String> UPL_CREATE_FIELD_LABELS = new LinkedHashMap<>();
    static {
        UPL_CREATE_FIELD_LABELS.put("poLineItemType", "PO Line Item Type");
        UPL_CREATE_FIELD_LABELS.put("poLineItemCode", "PO Line Item Code");
        UPL_CREATE_FIELD_LABELS.put("poLineDescription", "PO Line Description");
        UPL_CREATE_FIELD_LABELS.put("poLineQuantity", "PO Line Quantity");
        UPL_CREATE_FIELD_LABELS.put("poLineUnitPrice", "PO Line Unit Price");
        UPL_CREATE_FIELD_LABELS.put("uplLineItemType", "UPL Item Type");
        UPL_CREATE_FIELD_LABELS.put("uplLineItemCode", "UPL Line-Item Code");
        UPL_CREATE_FIELD_LABELS.put("uplLineDescription", "UPL Line Description");
        UPL_CREATE_FIELD_LABELS.put("uplLineQuantity", "UPL Line Qty");
        UPL_CREATE_FIELD_LABELS.put("uplLineUnitPrice", "UPL Unit Price");
        UPL_CREATE_FIELD_LABELS.put("uom", "UOM");
        UPL_CREATE_FIELD_LABELS.put("currency", "Currency");
        UPL_CREATE_FIELD_LABELS.put("activeOrPassive", "Active/Passive");
        UPL_CREATE_FIELD_LABELS.put("uplItemSerialized", "Serialized");
        UPL_CREATE_FIELD_LABELS.put("projectName", "Project Name");
        UPL_CREATE_FIELD_LABELS.put("poType", "PO Type");
        UPL_CREATE_FIELD_LABELS.put("releaseNumber", "Release Number");
        UPL_CREATE_FIELD_LABELS.put("substituteItemCode", "Substitute Item Code");
        UPL_CREATE_FIELD_LABELS.put("remarks", "Remarks");
        UPL_CREATE_FIELD_LABELS.put("vendor", "Vendor");
        UPL_CREATE_FIELD_LABELS.put("manufacturer", "Manufacturer");
        UPL_CREATE_FIELD_LABELS.put("countryOfOrigin", "Country of Origin");
        UPL_CREATE_FIELD_LABELS.put("zainItemCategoryCode", "Zain Item Category Code");
        UPL_CREATE_FIELD_LABELS.put("zainItemCategoryDescription", "Zain Item Category Description");
    }

    /** One {label, "", value} row per field of a CREATE request's new line - EVERY field the bulk
     *  upload template can carry, including ones left blank/null in the upload (shown as "(empty)",
     *  matching jsonValueToDisplayString's convention for UPDATE rows below) - not just the
     *  populated ones, so the export always reflects the whole record actually committed to
     *  tb_PurchaseOrderUPL. The "old value" column is always blank since there's nothing to diff a
     *  brand new line against. Kept separate from parseFieldChangeRows (which the Audit Trail
     *  export also shares and has no newLineDetails data of its own) rather than folding this in there. */
    private List<String[]> createLineDetailRows(Map<String, Object> newLineDetails) {
        List<String[]> rows = new ArrayList<>();
        for (Map.Entry<String, String> labelEntry : UPL_CREATE_FIELD_LABELS.entrySet()) {
            Object value = newLineDetails.get(labelEntry.getKey());
            String valueStr = cellToString(value);
            rows.add(new String[]{labelEntry.getValue(), "", valueStr.isBlank() ? "(empty)" : valueStr});
        }
        return rows;
    }

    @PostMapping(value = "/upl/change-requests/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startUplChangeRequestExport(@RequestBody Map<String, Object> body) {
        Integer userId = body != null && body.get("userId") != null
                ? Integer.valueOf(String.valueOf(body.get("userId"))) : null;
        if (userId == null) {
            Map<String, String> resp = new HashMap<>();
            resp.put("errorMessage", "userId is required");
            return ResponseEntity.badRequest().body(resp);
        }
        // Optional: the IDs the grid shows once its "Filter By" conditions are applied, so the
        // file matches the screen. Absent = no filters = everything assigned to this approver.
        Set<Long> recordIds = null;
        if (body.get("recordIds") instanceof List) {
            recordIds = new HashSet<>();
            for (Object id : (List<?>) body.get("recordIds")) {
                if (id != null) {
                    recordIds.add(Long.valueOf(String.valueOf(id)));
                }
            }
        }
        final Set<Long> filteredRecordIds = recordIds;

        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType("uplChangeRequestApprovals");
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);

        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runUplChangeRequestExportJob(jobId, userId, filteredRecordIds)));

        Map<String, String> resp = new HashMap<>();
        resp.put("jobId", jobId);
        return ResponseEntity.accepted().body(resp);
    }

    @GetMapping(value = "/upl/change-requests/export/{jobId}/status")
    public ResponseEntity<?> getUplChangeRequestExportStatus(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        Map<String, Object> resp = new HashMap<>();
        resp.put("jobId", job.getJobId());
        resp.put("status", job.getStatus());
        resp.put("rowsWritten", job.getRowsWritten());
        resp.put("sheetCount", job.getSheetCount());
        resp.put("fileName", job.getFileName());
        resp.put("errorMessage", job.getErrorMessage());
        return ResponseEntity.ok(resp);
    }

    @GetMapping(value = "/upl/change-requests/export/{jobId}/download")
    public ResponseEntity<?> downloadUplChangeRequestExport(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        if (!ExportJob.STATUS_DONE.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Export not ready yet, status=" + job.getStatus());
        }
        File file = new File(job.getFilePath());
        if (!file.exists()) {
            return ResponseEntity.status(HttpStatus.GONE).body("Export file no longer available");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.add("Content-Disposition", "attachment; filename=" + job.getFileName());
        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(file));
    }

    /** @param recordIds when not null, only these of the approver's assigned requests are exported */
    private void runUplChangeRequestExportJob(String jobId, Integer userId, Set<Long> recordIds) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("UPL change request export job {} disappeared before it could start", jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        try {
            List<UplChangeRequest> requests = uplChangeRequestService.findAssignedToApprover(userId);
            if (recordIds != null) {
                // Still limited to the approver's own assignments, whatever IDs the client sends.
                requests = requests.stream()
                        .filter(r -> recordIds.contains(r.getRecordId()))
                        .collect(Collectors.toList());
            }

            if (requests.isEmpty()) {
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage(recordIds != null
                        ? "No change requests assigned to you match the filters."
                        : "No change requests are currently assigned to you for approval.");
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }
            List<Map<String, Object>> enriched = uplChangeRequestService.enrichWithUplLineDetails(requests);

            File dir = new File(exportDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String storedFileName = "upl_change_request_approvals_export_"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + "_" + jobId.substring(0, 8) + ".xlsx";
            File outFile = new File(dir, storedFileName);

            int rowsWritten = buildUplChangeRequestExcelToFile(enriched, outFile);

            LocalDateTime completedAt = LocalDateTime.now();
            job.setStatus(ExportJob.STATUS_DONE);
            job.setFileName("UPL_APPROVALS" + (recordIds != null ? "_FILTERED" : "") + "_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
            job.setRowsWritten(rowsWritten);
            job.setSheetCount(1);
            job.setCompletedAt(completedAt);
            exportJobRepository.save(job);
            logger.info("UPL change request export job {} complete — {} request(s), {} row(s)",
                    jobId, requests.size(), rowsWritten);
        } catch (Exception ex) {
            logger.error("UPL change request export job {} failed", jobId, ex);
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(ex.getMessage());
            job.setCompletedAt(LocalDateTime.now());
            exportJobRepository.save(job);
        }
    }

    /** Returns the total number of data rows written (one per changed field, not one per
     *  request - see {@link #parseFieldChangeRows}). Takes the poNumber/poLineNumber/uplLine-
     *  enriched map shape from {@link UplChangeRequestService#enrichWithUplLineDetails}. */
    private int buildUplChangeRequestExcelToFile(List<Map<String, Object>> requests, File outFile) throws IOException {
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(DEFAULT_FETCH_SIZE)) {
            CellStyle headerStyle = workbook.createCellStyle();
            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.BLACK.getIndex());
            headerStyle.setFont(headerFont);

            Sheet sheet = workbook.createSheet("UPL Approvals");
            Row headerRow = sheet.createRow(0);
            for (int i = 0; i < UPL_CHANGE_REQUEST_EXPORT_HEADERS.length; i++) {
                Cell cell = headerRow.createCell(i);
                cell.setCellValue(UPL_CHANGE_REQUEST_EXPORT_HEADERS[i]);
                cell.setCellStyle(headerStyle);
            }

            DateTimeFormatter requestedAtFormat = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm");
            int rowNum = 1;
            for (Map<String, Object> cr : requests) {
                Object changeType = cr.get("changeType");
                String changeTypeStr = changeType != null ? changeType.toString() : null;
                Object requestedAtObj = cr.get("requestedAt");
                String requestedAtText = requestedAtObj instanceof LocalDateTime
                        ? ((LocalDateTime) requestedAtObj).format(requestedAtFormat)
                        : cellToString(requestedAtObj);
                Object fieldChanges = cr.get("fieldChanges");

                // One row per changed field (matching the grid's own "Change" detail dialog table).
                // CREATE has no fieldChanges diff (nothing to diff a brand new line against), but
                // enrichWithUplLineDetails attaches the new line's own fields under "newLineDetails" -
                // use those instead so a CREATE request gets one populated row per field here too,
                // rather than parseFieldChangeRows's usual single blank row for an empty diff.
                // Every other column repeats the same request-level values on each of those rows.
                @SuppressWarnings("unchecked")
                Map<String, Object> newLineDetails = (Map<String, Object>) cr.get("newLineDetails");
                List<String[]> fieldRows = "CREATE".equals(changeTypeStr) && newLineDetails != null
                        ? createLineDetailRows(newLineDetails)
                        : parseFieldChangeRows(changeTypeStr, fieldChanges != null ? fieldChanges.toString() : null, cr.get("recordId"));
                for (String[] fieldChange : fieldRows) {
                    Row row = sheet.createRow(rowNum++);
                    row.createCell(0).setCellValue(cellToString(cr.get("recordId")));
                    row.createCell(1).setCellValue(changeTypeStr != null ? changeTypeStr : "");
                    row.createCell(2).setCellValue(cellToString(cr.get("uplRecordNo")));
                    row.createCell(3).setCellValue(cellToString(cr.get("poNumber")));
                    row.createCell(4).setCellValue(cellToString(cr.get("poLineNumber")));
                    row.createCell(5).setCellValue(cellToString(cr.get("uplLine")));
                    row.createCell(6).setCellValue(cellToString(cr.get("currentLevelNo")) + " of " + cellToString(cr.get("totalLevels")));
                    row.createCell(7).setCellValue(fieldChange[0]);
                    row.createCell(8).setCellValue(fieldChange[1]);
                    row.createCell(9).setCellValue(fieldChange[2]);
                    row.createCell(10).setCellValue(cellToString(cr.get("requestedByName")));
                    row.createCell(11).setCellValue(requestedAtText);
                }
            }

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            workbook.dispose();
            return rowNum - 1;
        }
    }

    /**
     * One {field label, old value, new value} triple per changed field - mirrors
     * UPLApprovalGrid.js's / UPLAuditTrailGrid.js's "Change" detail dialog table exactly, e.g.
     * {"UPL Line Qty", "1020", "1025"}. A DELETE request (no field-level diff) or an
     * unparseable/empty diff still gets exactly one row, describing that instead, so every
     * request contributes at least one export row. Shared by both UPL exports (Approval and
     * Audit Trail) since both flatten the same {@code fieldChanges} JSON column the same way.
     */
    private List<String[]> parseFieldChangeRows(String changeType, String fieldChangesJson, Object logId) {
        List<String[]> rows = new ArrayList<>();
        if ("DELETE".equals(changeType)) {
            rows.add(new String[]{"(whole UPL line)", "", "Deleted"});
            return rows;
        }
        if (fieldChangesJson != null && !fieldChangesJson.isEmpty()) {
            try {
                JsonObject diff = new JsonParser().parse(fieldChangesJson).getAsJsonObject();
                for (Map.Entry<String, JsonElement> entry : diff.entrySet()) {
                    String label = UPL_CHANGE_FIELD_LABELS.getOrDefault(entry.getKey(), entry.getKey());
                    JsonObject pair = entry.getValue().getAsJsonObject();
                    rows.add(new String[]{
                            label,
                            jsonValueToDisplayString(pair.get("old")),
                            jsonValueToDisplayString(pair.get("new")),
                    });
                }
            } catch (Exception ex) {
                logger.warn("Could not parse fieldChanges for UPL change request {}", logId, ex);
            }
        }
        if (rows.isEmpty()) {
            rows.add(new String[]{"", "", ""});
        }
        return rows;
    }

    private String jsonValueToDisplayString(JsonElement el) {
        if (el == null || el.isJsonNull()) {
            return "(empty)";
        }
        return el.getAsString();
    }

    // ============================================================================
    // UPL Audit Trail Export — job-based (start/status/download)
    // ============================================================================
    // Exports what the "UPL Audit Trail" page (/uplAuditTrail) shows: reuses
    // ReportsController.uplAuditTrailColumns/UPL_AUDIT_TRAIL_SELECT/UPL_AUDIT_TRAIL_FROM directly
    // (same filter map, same SELECT/JOINs as filterUplAuditTrail) so fetch and export can never
    // drift apart. Same "Field"/"Old Value"/"New Value" per-changed-field row expansion as the
    // UPL Approval export above, applied on top of the audit SQL's existing one-row-per-decision-
    // level shape - so a request with 2 changed fields and 1 decision so far becomes 2 export rows.

    private static final String[] UPL_AUDIT_TRAIL_EXPORT_HEADERS = {
            "Request ID", "UPL Line ID", "PO Number", "PO Line", "UPL Line", "Type",
            "Field", "Old Value", "New Value", "Request Status", "Level", "Requested By", "Requested At",
            "Decided Level", "Action", "Actioned By", "Actioned At", "Comments"
    };

    @PostMapping(value = "/uplAuditTrailFilter/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startUplAuditTrailExport(
            @RequestBody(required = false) Map<String, String> filters) {
        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType("uplAuditTrail");
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);

        Map<String, String> effectiveFilters = filters != null ? filters : new HashMap<>();
        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runUplAuditTrailExportJob(jobId, effectiveFilters)));

        Map<String, String> resp = new HashMap<>();
        resp.put("jobId", jobId);
        return ResponseEntity.accepted().body(resp);
    }

    @GetMapping(value = "/uplAuditTrailFilter/export/{jobId}/status")
    public ResponseEntity<?> getUplAuditTrailExportStatus(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        Map<String, Object> resp = new HashMap<>();
        resp.put("jobId", job.getJobId());
        resp.put("status", job.getStatus());
        resp.put("rowsWritten", job.getRowsWritten());
        resp.put("sheetCount", job.getSheetCount());
        resp.put("fileName", job.getFileName());
        resp.put("errorMessage", job.getErrorMessage());
        return ResponseEntity.ok(resp);
    }

    @GetMapping(value = "/uplAuditTrailFilter/export/{jobId}/download")
    public ResponseEntity<?> downloadUplAuditTrailExport(@PathVariable String jobId) {
        Optional<ExportJob> jobOpt = exportJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ExportJob job = jobOpt.get();
        if (!ExportJob.STATUS_DONE.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Export not ready yet, status=" + job.getStatus());
        }
        File file = new File(job.getFilePath());
        if (!file.exists()) {
            return ResponseEntity.status(HttpStatus.GONE).body("Export file no longer available");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.add("Content-Disposition", "attachment; filename=" + job.getFileName());
        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(file));
    }

    private void runUplAuditTrailExportJob(String jobId, Map<String, String> filters) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("UPL audit trail export job {} disappeared before it could start", jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        try {
            String whereClause = " WHERE 1=1";
            List<Object> params = new ArrayList<>();
            for (Map.Entry<String, String> entry : filters.entrySet()) {
                if (ReportsController.uplAuditTrailColumns.containsKey(entry.getKey())
                        && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    whereClause += " AND " + ReportsController.uplAuditTrailColumns.get(entry.getKey()) + " = ?";
                    params.add(entry.getValue());
                }
            }

            String countSql = "SELECT COUNT(*) " + ReportsController.UPL_AUDIT_TRAIL_FROM + whereClause;
            int totalRecords = jdbcTemplate.queryForObject(countSql, params.toArray(), Integer.class);

            if (totalRecords > MAX_UPL_AUDIT_TRAIL_EXPORT_RECORDS) {
                logger.warn("UPL audit trail export job {} would return {} records, exceeding limit of {}",
                        jobId, totalRecords, MAX_UPL_AUDIT_TRAIL_EXPORT_RECORDS);
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage(String.format(
                        "Export would return %d records. Maximum allowed is %d. Please add more filters.",
                        totalRecords, MAX_UPL_AUDIT_TRAIL_EXPORT_RECORDS));
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }

            String sql = ReportsController.UPL_AUDIT_TRAIL_SELECT + ReportsController.UPL_AUDIT_TRAIL_FROM
                    + whereClause + " ORDER BY cr.recordId DESC, d.levelNo ASC";
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, params.toArray());
            ReportsController.attachNewLineDetailsToUplAuditRows(rows, uplChangeRequestService);

            if (rows.isEmpty()) {
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage("No data found matching the specified filters.");
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }

            File dir = new File(exportDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String storedFileName = "upl_audit_trail_export_"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + "_" + jobId.substring(0, 8) + ".xlsx";
            File outFile = new File(dir, storedFileName);

            int rowsWritten = buildUplAuditTrailExcelToFile(rows, outFile);

            LocalDateTime completedAt = LocalDateTime.now();
            job.setStatus(ExportJob.STATUS_DONE);
            String filterTag = !filters.isEmpty() ? "_FILTERED" : "";
            job.setFileName("UPL_AUDIT_TRAIL" + filterTag + "_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
            job.setRowsWritten(rowsWritten);
            job.setSheetCount(1);
            job.setCompletedAt(completedAt);
            exportJobRepository.save(job);
            logger.info("UPL audit trail export job {} complete — {} decision row(s), {} export row(s)",
                    jobId, rows.size(), rowsWritten);
        } catch (Exception ex) {
            logger.error("UPL audit trail export job {} failed", jobId, ex);
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(ex.getMessage());
            job.setCompletedAt(LocalDateTime.now());
            exportJobRepository.save(job);
        }
    }

    /** Returns the total number of data rows written (one per changed field per audit row - see
     *  {@link #parseFieldChangeRows}). */
    private int buildUplAuditTrailExcelToFile(List<Map<String, Object>> rows, File outFile) throws IOException {
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(DEFAULT_FETCH_SIZE)) {
            CellStyle headerStyle = workbook.createCellStyle();
            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.BLACK.getIndex());
            headerStyle.setFont(headerFont);

            Sheet sheet = workbook.createSheet("UPL Audit Trail");
            Row headerRow = sheet.createRow(0);
            for (int i = 0; i < UPL_AUDIT_TRAIL_EXPORT_HEADERS.length; i++) {
                Cell cell = headerRow.createCell(i);
                cell.setCellValue(UPL_AUDIT_TRAIL_EXPORT_HEADERS[i]);
                cell.setCellStyle(headerStyle);
            }

            int rowNum = 1;
            for (Map<String, Object> auditRow : rows) {
                Object changeType = auditRow.get("changeType");
                Object fieldChanges = auditRow.get("fieldChanges");
                Object currentLevelNo = auditRow.get("currentLevelNo");
                Object totalLevels = auditRow.get("totalLevels");
                String levelText = cellToString(currentLevelNo) + " of " + cellToString(totalLevels);

                // CREATE has no fieldChanges diff (nothing to diff a brand new line against), but
                // attachNewLineDetailsToUplAuditRows attaches the new line's own fields under
                // "newLineDetails" (mirrors buildUplChangeRequestExcelToFile's own CREATE branch
                // above) - use those instead of parseFieldChangeRows's usual single blank row.
                @SuppressWarnings("unchecked")
                Map<String, Object> newLineDetails = (Map<String, Object>) auditRow.get("newLineDetails");
                String changeTypeStr = changeType != null ? changeType.toString() : null;
                List<String[]> fieldRows = "CREATE".equals(changeTypeStr) && newLineDetails != null
                        ? createLineDetailRows(newLineDetails)
                        : parseFieldChangeRows(changeTypeStr, fieldChanges != null ? fieldChanges.toString() : null, auditRow.get("recordId"));
                for (String[] fieldChange : fieldRows) {
                    Row row = sheet.createRow(rowNum++);
                    row.createCell(0).setCellValue(cellToString(auditRow.get("recordId")));
                    row.createCell(1).setCellValue(cellToString(auditRow.get("uplRecordNo")));
                    row.createCell(2).setCellValue(cellToString(auditRow.get("poNumber")));
                    row.createCell(3).setCellValue(cellToString(auditRow.get("poLineNumber")));
                    row.createCell(4).setCellValue(cellToString(auditRow.get("uplLine")));
                    row.createCell(5).setCellValue(cellToString(changeType));
                    row.createCell(6).setCellValue(fieldChange[0]);
                    row.createCell(7).setCellValue(fieldChange[1]);
                    row.createCell(8).setCellValue(fieldChange[2]);
                    row.createCell(9).setCellValue(cellToString(auditRow.get("requestStatus")));
                    row.createCell(10).setCellValue(levelText);
                    row.createCell(11).setCellValue(cellToString(auditRow.get("requestedByName")));
                    row.createCell(12).setCellValue(cellToString(auditRow.get("requestedAt")));
                    row.createCell(13).setCellValue(cellToString(auditRow.get("levelNo")));
                    row.createCell(14).setCellValue(cellToString(auditRow.get("decision")));
                    row.createCell(15).setCellValue(cellToString(auditRow.get("decidedByName")));
                    row.createCell(16).setCellValue(cellToString(auditRow.get("decidedAt")));
                    row.createCell(17).setCellValue(cellToString(auditRow.get("comments")));
                }
            }

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            workbook.dispose();
            return rowNum - 1;
        }
    }

    // ============================================================================
    // TAG Numbers + TAG Number Audit Trail Exports — job-based (start/status/download)
    // ============================================================================
    // Export what the "TAG Numbers" (/tagNumbers) and "TAG Number Audit Trail"
    // (/tagNumberAuditTrail) pages show, filtered by the same request body through
    // TagNumberFilterBuilder so fetch and export never drift apart. Rows are read with a
    // streaming ResultSet and written to an SXSSFWorkbook, rolling over to a new sheet at
    // MAX_ROWS_PER_SHEET, like the acceptance report export.

    private static final int MAX_TAG_NUMBER_EXPORT_RECORDS = 500_000;

    // Same first four headers as the bulk upload template, so an export can be edited and
    // re-uploaded to update TAG Numbers by Record No.
    private static final List<String> TAG_NUMBER_EXPORT_HEADERS = Arrays.asList(
            "Record No", "TAG Number", "Vendor Number", "Status", "Comment", "Vendor Name", "Request No",
            "Created By", "Created Date", "Last Updated By", "Last Updated Date");
    private static final List<String> TAG_NUMBER_EXPORT_FIELDS = Arrays.asList(
            "recordNo", "tagNumber", "vendorNumber", "status", "comment", "vendorName", "requestNo",
            "createdBy", "createdDate", "lastUpdatedBy", "lastUpdatedDate");

    private static final List<String> TAG_NUMBER_AUDIT_TRAIL_EXPORT_HEADERS = Arrays.asList(
            "Audit ID", "TAG Record No", "Type", "TAG Number", "Vendor Number", "Vendor Name",
            "Field", "Old Value", "New Value", "Changed By", "Changed At", "Batch");

    // LinkedHashMap: also the display order - MySQL's JSON column doesn't keep fieldChanges' key order.
    private static final Map<String, String> TAG_NUMBER_FIELD_LABELS = new LinkedHashMap<>();
    static {
        TAG_NUMBER_FIELD_LABELS.put("tagNumber", "TAG Number");
        TAG_NUMBER_FIELD_LABELS.put("vendorNumber", "Vendor Number");
        TAG_NUMBER_FIELD_LABELS.put("vendorName", "Vendor Name");
        TAG_NUMBER_FIELD_LABELS.put("status", "Status");
        TAG_NUMBER_FIELD_LABELS.put("comment", "Comment");
        TAG_NUMBER_FIELD_LABELS.put("requestNo", "Request No");
    }

    @PostMapping(value = "/tagNumbers/filter/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startTagNumberExport(
            @RequestBody(required = false) Map<String, Object> body) {
        String jobId = newExportJob("tagNumbers");
        Map<String, Object> effectiveBody = body != null ? body : new HashMap<>();
        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runTagNumberExportJob(jobId, effectiveBody, false)));
        return ResponseEntity.accepted().body(Collections.singletonMap("jobId", jobId));
    }

    @GetMapping(value = "/tagNumbers/filter/export/{jobId}/status")
    public ResponseEntity<?> getTagNumberExportStatus(@PathVariable String jobId) {
        // Same job table and response shape as the UPL audit trail export.
        return getUplAuditTrailExportStatus(jobId);
    }

    @GetMapping(value = "/tagNumbers/filter/export/{jobId}/download")
    public ResponseEntity<?> downloadTagNumberExport(@PathVariable String jobId) {
        return downloadUplAuditTrailExport(jobId);
    }

    @PostMapping(value = "/tagNumberAuditTrailFilter/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startTagNumberAuditTrailExport(
            @RequestBody(required = false) Map<String, Object> body) {
        String jobId = newExportJob("tagNumberAuditTrail");
        Map<String, Object> effectiveBody = body != null ? body : new HashMap<>();
        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runTagNumberExportJob(jobId, effectiveBody, true)));
        return ResponseEntity.accepted().body(Collections.singletonMap("jobId", jobId));
    }

    @GetMapping(value = "/tagNumberAuditTrailFilter/export/{jobId}/status")
    public ResponseEntity<?> getTagNumberAuditTrailExportStatus(@PathVariable String jobId) {
        return getUplAuditTrailExportStatus(jobId);
    }

    @GetMapping(value = "/tagNumberAuditTrailFilter/export/{jobId}/download")
    public ResponseEntity<?> downloadTagNumberAuditTrailExport(@PathVariable String jobId) {
        return downloadUplAuditTrailExport(jobId);
    }

    private String newExportJob(String reportType) {
        String jobId = UUID.randomUUID().toString();
        ExportJob job = new ExportJob();
        job.setJobId(jobId);
        job.setReportType(reportType);
        job.setStatus(ExportJob.STATUS_PENDING);
        job.setRowsWritten(0);
        job.setSheetCount(0);
        job.setCreatedAt(LocalDateTime.now());
        exportJobRepository.save(job);
        return jobId;
    }

    /** auditTrail false = the TAG Numbers page, true = the TAG Number Audit Trail page. */
    private void runTagNumberExportJob(String jobId, Map<String, Object> body, boolean auditTrail) {
        String what = auditTrail ? "TAG Number audit trail" : "TAG Number";
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("{} export job {} disappeared before it could start", what, jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        File outFile = null;
        try {
            Map<String, TagNumberFilterBuilder.Column> columns = auditTrail
                    ? TagNumberFilterBuilder.AUDIT_TRAIL_COLUMNS : TagNumberFilterBuilder.TAG_NUMBER_COLUMNS;
            String from = auditTrail ? TagNumberFilterBuilder.AUDIT_TRAIL_FROM : TagNumberFilterBuilder.TAG_NUMBER_FROM;
            List<TagNumberFilterBuilder.Condition> conditions = TagNumberFilterBuilder.parseConditions(body, columns);
            List<Object> params = new ArrayList<>();
            String where = TagNumberFilterBuilder.buildWhere(columns, conditions, params);

            int maxRecords = auditTrail ? MAX_UPL_AUDIT_TRAIL_EXPORT_RECORDS : MAX_TAG_NUMBER_EXPORT_RECORDS;
            Integer totalRecords = jdbcTemplate.queryForObject("SELECT COUNT(*) " + from + where,
                    params.toArray(), Integer.class);
            String failure = null;
            if (totalRecords == null || totalRecords == 0) {
                failure = "No data found matching the specified filters.";
            } else if (totalRecords > maxRecords) {
                failure = String.format("Export would return %d records. Maximum allowed is %d. Please add more filters.",
                        totalRecords, maxRecords);
            }
            if (failure != null) {
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage(failure);
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }

            // Same row order as the page's default sort.
            String sql = auditTrail
                    ? TagNumberFilterBuilder.AUDIT_TRAIL_SELECT + from + where + " ORDER BY a.recordId DESC"
                    : TagNumberFilterBuilder.TAG_NUMBER_EXPORT_SELECT + from + where + " ORDER BY t.recordNo DESC";

            File dir = new File(exportDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String storedFileName = (auditTrail ? "tag_number_audit_trail_export_" : "tag_numbers_export_")
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + "_" + jobId.substring(0, 8) + ".xlsx";
            outFile = new File(dir, storedFileName);

            int sheetCount = auditTrail
                    ? writeTagNumberAuditTrailWorkbook(sql, params, outFile, job)
                    : writeTagNumberWorkbook(sql, params, outFile, job);

            LocalDateTime completedAt = LocalDateTime.now();
            job.setStatus(ExportJob.STATUS_DONE);
            String filterTag = TagNumberFilterBuilder.hasActiveConditions(conditions) ? "_FILTERED" : "";
            job.setFileName((auditTrail ? "TAG_NUMBER_AUDIT_TRAIL" : "TAG_NUMBERS") + filterTag + "_"
                    + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
            job.setSheetCount(sheetCount);
            job.setCompletedAt(completedAt);
            exportJobRepository.save(job);
            logger.info("{} export job {} complete — {} record(s), {} export row(s)",
                    what, jobId, totalRecords, job.getRowsWritten());
        } catch (Exception ex) {
            logger.error("{} export job {} failed", what, jobId, ex);
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(ex.getMessage());
            job.setCompletedAt(LocalDateTime.now());
            exportJobRepository.save(job);
            if (outFile != null && outFile.exists()) {
                outFile.delete();
            }
        }
    }

    /** One row per TAG Number. Returns the sheet count. */
    private int writeTagNumberWorkbook(String sql, List<Object> params, File outFile, ExportJob job) throws Exception {
        SXSSFWorkbook workbook = new SXSSFWorkbook(DEFAULT_FETCH_SIZE);
        try {
            TagExportSheets sheets = new TagExportSheets(workbook, "TAG Numbers", TAG_NUMBER_EXPORT_HEADERS, job);
            streamRows(sql, params, rs -> {
                Row row = sheets.nextRow();
                for (int i = 0; i < TAG_NUMBER_EXPORT_FIELDS.size(); i++) {
                    String field = TAG_NUMBER_EXPORT_FIELDS.get(i);
                    Cell cell = row.createCell(i);
                    if (field.equals("recordNo")) {
                        cell.setCellValue(rs.getLong(field));
                    } else {
                        String value = rs.getString(field);
                        cell.setCellValue(value != null ? value : "");
                    }
                }
            });
            sheets.finish();
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            return sheets.sheetCount;
        } finally {
            workbook.dispose();
        }
    }

    /** One row per changed field of each audit entry, like the UPL Audit Trail export. Returns the sheet count. */
    private int writeTagNumberAuditTrailWorkbook(String sql, List<Object> params, File outFile, ExportJob job) throws Exception {
        List<String> fieldOrder = new ArrayList<>(TAG_NUMBER_FIELD_LABELS.keySet());
        SXSSFWorkbook workbook = new SXSSFWorkbook(DEFAULT_FETCH_SIZE);
        try {
            TagExportSheets sheets = new TagExportSheets(workbook, "TAG Number Audit Trail",
                    TAG_NUMBER_AUDIT_TRAIL_EXPORT_HEADERS, job);
            streamRows(sql, params, rs -> {
                List<String[]> fieldRows = new ArrayList<>();
                String fieldChanges = rs.getString("fieldChanges");
                if (fieldChanges != null && !fieldChanges.isEmpty()) {
                    try {
                        JsonObject diff = JsonParser.parseString(fieldChanges).getAsJsonObject();
                        List<Map.Entry<String, JsonElement>> entries = new ArrayList<>(diff.entrySet());
                        entries.sort((a, b) -> Integer.compare(
                                fieldOrder.contains(a.getKey()) ? fieldOrder.indexOf(a.getKey()) : fieldOrder.size(),
                                fieldOrder.contains(b.getKey()) ? fieldOrder.indexOf(b.getKey()) : fieldOrder.size()));
                        for (Map.Entry<String, JsonElement> entry : entries) {
                            JsonObject pair = entry.getValue().getAsJsonObject();
                            fieldRows.add(new String[] {
                                    TAG_NUMBER_FIELD_LABELS.getOrDefault(entry.getKey(), entry.getKey()),
                                    jsonValueToDisplayString(pair.get("old")),
                                    jsonValueToDisplayString(pair.get("new")),
                            });
                        }
                    } catch (Exception ex) {
                        logger.warn("Could not parse fieldChanges for TAG Number audit row {}", rs.getString("recordId"), ex);
                    }
                }
                if (fieldRows.isEmpty()) {
                    fieldRows.add(new String[] {"", "", ""});
                }
                for (String[] fieldChange : fieldRows) {
                    Row row = sheets.nextRow();
                    row.createCell(0).setCellValue(rs.getLong("recordId"));
                    row.createCell(1).setCellValue(rs.getLong("tagRecordNo"));
                    row.createCell(2).setCellValue(nullToEmpty(rs.getString("changeType")));
                    row.createCell(3).setCellValue(nullToEmpty(rs.getString("tagNumber")));
                    row.createCell(4).setCellValue(nullToEmpty(rs.getString("vendorNumber")));
                    row.createCell(5).setCellValue(nullToEmpty(rs.getString("vendorName")));
                    row.createCell(6).setCellValue(fieldChange[0]);
                    row.createCell(7).setCellValue(fieldChange[1]);
                    row.createCell(8).setCellValue(fieldChange[2]);
                    row.createCell(9).setCellValue(nullToEmpty(rs.getString("changedByName")));
                    row.createCell(10).setCellValue(nullToEmpty(rs.getString("changedAt")));
                    row.createCell(11).setCellValue(nullToEmpty(rs.getString("batchId")));
                }
            });
            sheets.finish();
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            return sheets.sheetCount;
        } finally {
            workbook.dispose();
        }
    }

    /** Sheet + row bookkeeping for the TAG exports: header rows, sheet rollover, job progress. */
    private final class TagExportSheets {
        private final SXSSFWorkbook workbook;
        private final String baseName;
        private final List<String> headers;
        private final CellStyle headerStyle;
        private final ExportJob job;
        private Sheet sheet;
        private int rowIdx;
        int sheetCount;
        long rowsWritten;

        TagExportSheets(SXSSFWorkbook workbook, String baseName, List<String> headers, ExportJob job) {
            this.workbook = workbook;
            this.baseName = baseName;
            this.headers = headers;
            this.headerStyle = buildHeaderStyle(workbook);
            this.job = job;
            newSheet();
        }

        private void newSheet() {
            sheetCount++;
            sheet = workbook.createSheet(sheetCount == 1 ? baseName : baseName + " " + sheetCount);
            writeHeaderRow(sheet, headers, headerStyle);
            rowIdx = 1;
        }

        Row nextRow() {
            if (rowIdx > MAX_ROWS_PER_SHEET) {
                newSheet();
            }
            rowsWritten++;
            if (rowsWritten % PROGRESS_UPDATE_EVERY_N_ROWS == 0) {
                job.setRowsWritten(rowsWritten);
                job.setSheetCount(sheetCount);
                exportJobRepository.save(job);
            }
            return sheet.createRow(rowIdx++);
        }

        void finish() {
            job.setRowsWritten(rowsWritten);
            job.setSheetCount(sheetCount);
        }
    }

    @FunctionalInterface
    private interface ResultSetRowWriter {
        void write(ResultSet rs) throws SQLException;
    }

    /**
     * Runs sql on its own read-only connection with MySQL row streaming (fetch size
     * Integer.MIN_VALUE), handing each row to writer, and always ends the transaction - same
     * connection handling as runAcceptanceReportExportJob.
     */
    private void streamRows(String sql, List<Object> params, ResultSetRowWriter writer) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setReadOnly(true);
            conn.setAutoCommit(false);
            boolean committed = false;
            try {
                try (PreparedStatement ps = conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                    ps.setFetchSize(Integer.MIN_VALUE); // MySQL true streaming
                    int idx = 1;
                    for (Object p : params) {
                        ps.setObject(idx++, p);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            writer.write(rs);
                        }
                    }
                }
                conn.commit();
                committed = true;
            } finally {
                if (!committed) {
                    try {
                        conn.rollback();
                    } catch (Exception rollbackEx) {
                        logger.warn("Rollback failed for TAG Number export: {}", rollbackEx.getMessage());
                    }
                }
            }
        }
    }

    // ============================================================================
    // Received Serials Exports — job-based (start/status/download)
    // ============================================================================
    // Export what the two tabs of the Received Serials page (/serialNumbers) and the two tabs of
    // its audit trail (/serialNumberAuditTrail) show, filtered by the same request body:
    // "Received Outside ALM" (tb_SerialNumber - SerialNumberFilterBuilder) and "Raised in
    // Acceptance Requests" (tb_DCC_LN - RequestSerialNumberFilterBuilder), newest first - the
    // pages' default order. Same streaming and sheet rollover as the TAG exports.

    private static final int MAX_SERIAL_NUMBER_EXPORT_RECORDS = 1_000_000;

    // Same headers as each tab's bulk upload template (plus the read-only columns), so an export
    // can be edited and uploaded back.
    private static final List<String> SERIAL_NUMBER_EXPORT_HEADERS = Arrays.asList(
            "Record No", "Serial Number", "Item Code", "Organization Code", "Organization Name", "Invoice",
            "Validation Rule", "Comment", "Status", "Created By", "Created DateTime", "Updated By", "Updated DateTime");
    private static final List<String> SERIAL_NUMBER_EXPORT_FIELDS = Arrays.asList(
            "recordNo", "serialNumber", "itemCode", "organizationCode", "organizationName", "invoice",
            "validationRule", "comment", "status", "createdBy", "recordDatetime", "updatedBy", "updatedDatetime");
    private static final List<String> REQUEST_SERIAL_NUMBER_EXPORT_HEADERS = Arrays.asList(
            "Record Number", "Serial Number", "Item Code", "Actual Item Code", "Organization Code", "Organization Name",
            "Request No", "Request Status", "Invoice Number", "AWB No", "Validation Rule", "Status", "Comments", "Created By", "Created DateTime", "Updated By", "Updated DateTime");
    private static final List<String> REQUEST_SERIAL_NUMBER_EXPORT_FIELDS = Arrays.asList(
            "recordNo", "serialNumber", "itemCode", "actualItemCode", "organizationCode", "organizationName",
            "requestNo", "requestStatus", "invoiceNumber", "wayBillNumber", "validationRule", "status", "comment", "createdBy", "recordDatetime", "updatedBy", "updatedDatetime");

    // LinkedHashMap: also the display order - MySQL's JSON column doesn't keep fieldChanges' key order.
    private static final Map<String, String> SERIAL_NUMBER_FIELD_LABELS = new LinkedHashMap<>();
    static {
        SERIAL_NUMBER_FIELD_LABELS.put("serialNumber", "Serial Number");
        SERIAL_NUMBER_FIELD_LABELS.put("itemCode", "Item Code");
        SERIAL_NUMBER_FIELD_LABELS.put("organizationCode", "Organization Code");
        SERIAL_NUMBER_FIELD_LABELS.put("organizationName", "Organization Name");
        SERIAL_NUMBER_FIELD_LABELS.put("invoice", "Invoice");
        SERIAL_NUMBER_FIELD_LABELS.put("validationRule", "Validation Rule");
        SERIAL_NUMBER_FIELD_LABELS.put("comment", "Comment");
        SERIAL_NUMBER_FIELD_LABELS.put("status", "Status");
    }
    private static final Map<String, String> REQUEST_SERIAL_NUMBER_FIELD_LABELS = new LinkedHashMap<>();
    static {
        REQUEST_SERIAL_NUMBER_FIELD_LABELS.put("serialNumber", "Serial Number");
        REQUEST_SERIAL_NUMBER_FIELD_LABELS.put("itemCode", "Item Code");
        REQUEST_SERIAL_NUMBER_FIELD_LABELS.put("actualItemCode", "Actual Item Code");
        REQUEST_SERIAL_NUMBER_FIELD_LABELS.put("validationRule", "Validation Rule");
        REQUEST_SERIAL_NUMBER_FIELD_LABELS.put("status", "Status");
        REQUEST_SERIAL_NUMBER_FIELD_LABELS.put("comment", "Comments");
    }

    /**
     * One exportable Received Serials grid. A grid export writes `fields` under `headers`; an
     * audit trail export (fieldLabels set) writes one row per changed field, after the
     * `headers`-labelled `fields` that identify the entry.
     */
    private static final class SerialExport {
        final String what;
        final String sheetName;
        final String filePrefix;
        final Map<String, TagNumberFilterBuilder.Column> columns;
        final String select;
        final String from;
        final String orderSql;
        final List<String> headers;
        final List<String> fields;
        final Map<String, String> fieldLabels;

        SerialExport(String what, String sheetName, String filePrefix, Map<String, TagNumberFilterBuilder.Column> columns,
                String select, String from, String orderSql, List<String> headers, List<String> fields,
                Map<String, String> fieldLabels) {
            this.what = what;
            this.sheetName = sheetName;
            this.filePrefix = filePrefix;
            this.columns = columns;
            this.select = select;
            this.from = from;
            this.orderSql = orderSql;
            this.headers = headers;
            this.fields = fields;
            this.fieldLabels = fieldLabels;
        }

        boolean auditTrail() {
            return fieldLabels != null;
        }
    }

    private static final SerialExport SERIAL_NUMBERS_EXPORT = new SerialExport("Serial Number",
            "Serial Numbers", "SERIAL_NUMBERS", SerialNumberFilterBuilder.SERIAL_COLUMNS,
            SerialNumberFilterBuilder.SERIAL_SELECT, SerialNumberFilterBuilder.SERIAL_FROM,
            SerialNumberFilterBuilder.DEFAULT_ORDER_SQL, SERIAL_NUMBER_EXPORT_HEADERS, SERIAL_NUMBER_EXPORT_FIELDS, null);
    private static final SerialExport SERIAL_NUMBER_AUDIT_TRAIL_EXPORT = new SerialExport("Serial Number audit trail",
            "Serial Number Audit Trail", "SERIAL_NUMBER_AUDIT_TRAIL", SerialNumberFilterBuilder.AUDIT_TRAIL_COLUMNS,
            SerialNumberFilterBuilder.AUDIT_TRAIL_SELECT, SerialNumberFilterBuilder.AUDIT_TRAIL_FROM, "a.recordId",
            Arrays.asList("Audit ID", "Serial Record No"), Arrays.asList("recordId", "serialRecordNo"),
            SERIAL_NUMBER_FIELD_LABELS);
    private static final SerialExport REQUEST_SERIAL_NUMBERS_EXPORT = new SerialExport("Acceptance request serial number",
            "Acceptance Request Serials", "ACCEPTANCE_REQUEST_SERIAL_NUMBERS", RequestSerialNumberFilterBuilder.COLUMNS,
            RequestSerialNumberFilterBuilder.SELECT, RequestSerialNumberFilterBuilder.FROM,
            RequestSerialNumberFilterBuilder.DEFAULT_ORDER_SQL, REQUEST_SERIAL_NUMBER_EXPORT_HEADERS,
            REQUEST_SERIAL_NUMBER_EXPORT_FIELDS, null);
    private static final SerialExport REQUEST_SERIAL_NUMBER_AUDIT_TRAIL_EXPORT = new SerialExport(
            "Acceptance request serial number audit trail", "Acceptance Request Serials Audit",
            "ACCEPTANCE_REQUEST_SERIAL_NUMBER_AUDIT_TRAIL", RequestSerialNumberFilterBuilder.AUDIT_TRAIL_COLUMNS,
            RequestSerialNumberFilterBuilder.AUDIT_TRAIL_SELECT, RequestSerialNumberFilterBuilder.AUDIT_TRAIL_FROM,
            "a.recordId", Arrays.asList("Audit ID", "Record Number", "Request No", "Invoice Number", "AWB No"),
            Arrays.asList("recordId", "lineRecordNo", "requestNo", "invoiceNumber", "wayBillNumber"), REQUEST_SERIAL_NUMBER_FIELD_LABELS);

    @PostMapping(value = "/serialNumbers/filter/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startSerialNumberExport(
            @RequestBody(required = false) Map<String, Object> body) {
        return startSerialExport("serialNumbers", SERIAL_NUMBERS_EXPORT, body);
    }

    @GetMapping(value = "/serialNumbers/filter/export/{jobId}/status")
    public ResponseEntity<?> getSerialNumberExportStatus(@PathVariable String jobId) {
        return getUplAuditTrailExportStatus(jobId);
    }

    @GetMapping(value = "/serialNumbers/filter/export/{jobId}/download")
    public ResponseEntity<?> downloadSerialNumberExport(@PathVariable String jobId) {
        return downloadUplAuditTrailExport(jobId);
    }

    @PostMapping(value = "/serialNumberAuditTrailFilter/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startSerialNumberAuditTrailExport(
            @RequestBody(required = false) Map<String, Object> body) {
        return startSerialExport("serialNumberAuditTrail", SERIAL_NUMBER_AUDIT_TRAIL_EXPORT, body);
    }

    @GetMapping(value = "/serialNumberAuditTrailFilter/export/{jobId}/status")
    public ResponseEntity<?> getSerialNumberAuditTrailExportStatus(@PathVariable String jobId) {
        return getUplAuditTrailExportStatus(jobId);
    }

    @GetMapping(value = "/serialNumberAuditTrailFilter/export/{jobId}/download")
    public ResponseEntity<?> downloadSerialNumberAuditTrailExport(@PathVariable String jobId) {
        return downloadUplAuditTrailExport(jobId);
    }

    @PostMapping(value = "/requestSerialNumbers/filter/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startRequestSerialNumberExport(
            @RequestBody(required = false) Map<String, Object> body) {
        return startSerialExport("requestSerialNumbers", REQUEST_SERIAL_NUMBERS_EXPORT, body);
    }

    @GetMapping(value = "/requestSerialNumbers/filter/export/{jobId}/status")
    public ResponseEntity<?> getRequestSerialNumberExportStatus(@PathVariable String jobId) {
        return getUplAuditTrailExportStatus(jobId);
    }

    @GetMapping(value = "/requestSerialNumbers/filter/export/{jobId}/download")
    public ResponseEntity<?> downloadRequestSerialNumberExport(@PathVariable String jobId) {
        return downloadUplAuditTrailExport(jobId);
    }

    @PostMapping(value = "/requestSerialNumberAuditTrailFilter/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> startRequestSerialNumberAuditTrailExport(
            @RequestBody(required = false) Map<String, Object> body) {
        return startSerialExport("requestSerialNumberAuditTrail", REQUEST_SERIAL_NUMBER_AUDIT_TRAIL_EXPORT, body);
    }

    @GetMapping(value = "/requestSerialNumberAuditTrailFilter/export/{jobId}/status")
    public ResponseEntity<?> getRequestSerialNumberAuditTrailExportStatus(@PathVariable String jobId) {
        return getUplAuditTrailExportStatus(jobId);
    }

    @GetMapping(value = "/requestSerialNumberAuditTrailFilter/export/{jobId}/download")
    public ResponseEntity<?> downloadRequestSerialNumberAuditTrailExport(@PathVariable String jobId) {
        return downloadUplAuditTrailExport(jobId);
    }

    private ResponseEntity<Map<String, String>> startSerialExport(String jobType, SerialExport export,
            Map<String, Object> body) {
        String jobId = newExportJob(jobType);
        Map<String, Object> effectiveBody = body != null ? body : new HashMap<>();
        CompletableFuture.runAsync(() -> runWithExportGuard(jobId, () -> runSerialNumberExportJob(jobId, effectiveBody, export)));
        return ResponseEntity.accepted().body(Collections.singletonMap("jobId", jobId));
    }

    private void runSerialNumberExportJob(String jobId, Map<String, Object> body, SerialExport export) {
        ExportJob job = exportJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("{} export job {} disappeared before it could start", export.what, jobId);
            return;
        }
        job.setStatus(ExportJob.STATUS_RUNNING);
        exportJobRepository.save(job);

        File outFile = null;
        try {
            List<TagNumberFilterBuilder.Condition> conditions = TagNumberFilterBuilder.parseConditions(body, export.columns);
            List<Object> params = new ArrayList<>();
            String where = TagNumberFilterBuilder.buildWhere(export.columns, conditions, params);
            boolean filtered = TagNumberFilterBuilder.hasActiveConditions(conditions);
            long totalRecords = countRows(export.from + where, params);

            int maxRecords = export.auditTrail() ? MAX_UPL_AUDIT_TRAIL_EXPORT_RECORDS : MAX_SERIAL_NUMBER_EXPORT_RECORDS;
            String failure = null;
            if (totalRecords == 0) {
                failure = "No data found matching the specified filters.";
            } else if (totalRecords > maxRecords) {
                failure = String.format("Export would return %d records. Maximum allowed is %d. Please add more filters.",
                        totalRecords, maxRecords);
            }
            if (failure != null) {
                job.setStatus(ExportJob.STATUS_FAILED);
                job.setErrorMessage(failure);
                job.setCompletedAt(LocalDateTime.now());
                exportJobRepository.save(job);
                return;
            }

            File dir = new File(exportDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String storedFileName = export.filePrefix.toLowerCase(Locale.ROOT) + "_export_"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + "_" + jobId.substring(0, 8) + ".xlsx";
            outFile = new File(dir, storedFileName);

            String sql = export.select + export.from + where + " ORDER BY " + export.orderSql + " DESC";
            int sheetCount = export.auditTrail()
                    ? writeSerialNumberAuditTrailWorkbook(export, sql, params, outFile, job)
                    : writeSerialNumberWorkbook(export, sql, params, outFile, job);

            LocalDateTime completedAt = LocalDateTime.now();
            job.setStatus(ExportJob.STATUS_DONE);
            job.setFileName(export.filePrefix + (filtered ? "_FILTERED" : "")
                    + "_" + completedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".xlsx");
            job.setFilePath(outFile.getAbsolutePath());
            job.setSheetCount(sheetCount);
            job.setCompletedAt(completedAt);
            exportJobRepository.save(job);
            logger.info("{} export job {} complete — {} record(s), {} export row(s)",
                    export.what, jobId, totalRecords, job.getRowsWritten());
        } catch (Exception ex) {
            logger.error("{} export job {} failed", export.what, jobId, ex);
            job.setStatus(ExportJob.STATUS_FAILED);
            job.setErrorMessage(ex.getMessage());
            job.setCompletedAt(LocalDateTime.now());
            exportJobRepository.save(job);
            if (outFile != null && outFile.exists()) {
                outFile.delete();
            }
        }
    }

    private long countRows(String fromAndWhere, List<Object> params) {
        Long n = jdbcTemplate.queryForObject("SELECT COUNT(*) " + fromAndWhere, params.toArray(), Long.class);
        return n == null ? 0 : n;
    }

    /** One row per serial number. Returns the sheet count. */
    private int writeSerialNumberWorkbook(SerialExport export, String sql, List<Object> params, File outFile,
            ExportJob job) throws Exception {
        SXSSFWorkbook workbook = new SXSSFWorkbook(DEFAULT_FETCH_SIZE);
        try {
            TagExportSheets sheets = new TagExportSheets(workbook, export.sheetName, export.headers, job);
            streamRows(sql, params, rs -> {
                Row row = sheets.nextRow();
                for (int i = 0; i < export.fields.size(); i++) {
                    String field = export.fields.get(i);
                    Cell cell = row.createCell(i);
                    if (field.equals("recordNo")) {
                        long recordNo = rs.getLong(field);
                        if (rs.wasNull()) {
                            cell.setCellValue("");
                        } else {
                            cell.setCellValue(recordNo);
                        }
                    } else {
                        cell.setCellValue(nullToEmpty(rs.getString(field)));
                    }
                }
            });
            sheets.finish();
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            return sheets.sheetCount;
        } finally {
            workbook.dispose();
        }
    }

    /** One row per changed field of each audit entry, like the TAG Number Audit Trail export. Returns the sheet count. */
    private int writeSerialNumberAuditTrailWorkbook(SerialExport export, String sql, List<Object> params, File outFile,
            ExportJob job) throws Exception {
        List<String> fieldOrder = new ArrayList<>(export.fieldLabels.keySet());
        List<String> headers = new ArrayList<>(export.headers);
        headers.addAll(Arrays.asList("Type", "Serial Number", "Item Code", "Field", "Old Value", "New Value",
                "Changed By", "Changed At", "Batch"));
        SXSSFWorkbook workbook = new SXSSFWorkbook(DEFAULT_FETCH_SIZE);
        try {
            TagExportSheets sheets = new TagExportSheets(workbook, export.sheetName, headers, job);
            streamRows(sql, params, rs -> {
                List<String[]> fieldRows = new ArrayList<>();
                String fieldChanges = rs.getString("fieldChanges");
                if (fieldChanges != null && !fieldChanges.isEmpty()) {
                    try {
                        JsonObject diff = JsonParser.parseString(fieldChanges).getAsJsonObject();
                        List<Map.Entry<String, JsonElement>> entries = new ArrayList<>(diff.entrySet());
                        entries.sort((a, b) -> Integer.compare(
                                fieldOrder.contains(a.getKey()) ? fieldOrder.indexOf(a.getKey()) : fieldOrder.size(),
                                fieldOrder.contains(b.getKey()) ? fieldOrder.indexOf(b.getKey()) : fieldOrder.size()));
                        for (Map.Entry<String, JsonElement> entry : entries) {
                            JsonObject pair = entry.getValue().getAsJsonObject();
                            fieldRows.add(new String[] {
                                    export.fieldLabels.getOrDefault(entry.getKey(), entry.getKey()),
                                    jsonValueToDisplayString(pair.get("old")),
                                    jsonValueToDisplayString(pair.get("new")),
                            });
                        }
                    } catch (Exception ex) {
                        logger.warn("Could not parse fieldChanges for {} row {}", export.what, rs.getString("recordId"), ex);
                    }
                }
                if (fieldRows.isEmpty()) {
                    fieldRows.add(new String[] {"", "", ""});
                }
                for (String[] fieldChange : fieldRows) {
                    Row row = sheets.nextRow();
                    int c = 0;
                    for (String field : export.fields) {
                        if (field.equals("requestNo") || field.equals("invoiceNumber") || field.equals("wayBillNumber")) {
                            row.createCell(c++).setCellValue(nullToEmpty(rs.getString(field)));
                        } else {
                            row.createCell(c++).setCellValue(rs.getLong(field));
                        }
                    }
                    row.createCell(c++).setCellValue(nullToEmpty(rs.getString("changeType")));
                    row.createCell(c++).setCellValue(nullToEmpty(rs.getString("serialNumber")));
                    row.createCell(c++).setCellValue(nullToEmpty(rs.getString("itemCode")));
                    row.createCell(c++).setCellValue(fieldChange[0]);
                    row.createCell(c++).setCellValue(fieldChange[1]);
                    row.createCell(c++).setCellValue(fieldChange[2]);
                    row.createCell(c++).setCellValue(nullToEmpty(rs.getString("changedByName")));
                    row.createCell(c++).setCellValue(nullToEmpty(rs.getString("changedAt")));
                    row.createCell(c).setCellValue(nullToEmpty(rs.getString("batchId")));
                }
            });
            sheets.finish();
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                workbook.write(fos);
            }
            return sheets.sheetCount;
        } finally {
            workbook.dispose();
        }
    }

    private static String nullToEmpty(String value) {
        return value != null ? value : "";
    }

    private String cellToString(Object value) {
        return value != null ? value.toString() : "";
    }

    // ============================================================================
    // Shared Utilities
    // ============================================================================

    private String convertToSqlDate(String input) {
        if (input == null || input.trim().isEmpty()) return "";
        try {
            DateTimeFormatter outputFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");
            for (String pattern : new String[]{"dd-MM-yyyy", "yyyy-MM-dd", "MM/dd/yyyy"}) {
                try {
                    return LocalDate.parse(input, DateTimeFormatter.ofPattern(pattern))
                            .format(outputFormatter);
                } catch (DateTimeParseException ignored) {}
            }
            throw new IllegalArgumentException("Invalid date format: " + input);
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Invalid date format: " + input + ". Supported: dd-MM-yyyy, yyyy-MM-dd, MM/dd/yyyy");
        }
    }

    private static String safeGetAsString(JsonObject obj, String member) {
        try {
            if (!obj.has(member) || obj.get(member).isJsonNull()) return null;
            return obj.get(member).getAsString();
        } catch (Exception ex) {
            return null;
        }
    }

    @SuppressWarnings("unused")
    private void sendEmptyWorkbook(HttpServletResponse response, String message) throws IOException {
        SXSSFWorkbook wb = new SXSSFWorkbook(10);
        try {
            Sheet s = wb.createSheet("Empty");
            s.createRow(0).createCell(0).setCellValue(message);
            response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            response.setHeader("Content-Disposition", "attachment; filename=purchase_orders_export.xlsx");
            try (BufferedOutputStream bos = new BufferedOutputStream(response.getOutputStream(), 32 * 1024)) {
                wb.write(bos);
                bos.flush();
            }
            response.flushBuffer();
        } finally {
            wb.dispose();
        }
    }
}