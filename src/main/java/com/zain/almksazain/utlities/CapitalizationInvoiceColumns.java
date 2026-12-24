package com.zain.almksazain.utlities;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * The invoice columns of the Capitalization report (Invoice Number, AWB No, Invoice Submission Date, Invoice Submitted By,
 * Last Invoice Update Date, Invoice Updated By), shared by /reports/v2/capitalizationReport,
 * /filterCapitalizationReports and the capitalization export so the grid, its filters and the Excel file agree.
 *
 * The values come from tb_DCC (see WorkFlow-Management sql/awaiting_invoice_journey.sql): invoiceSubmittedBy /
 * invoiceSubmittedDate are set when the number is first entered; invoiceDecidedBy (a tb_SystemUsers id) /
 * invoiceDecidedDate on every entry or update. "Last update" is only shown once the number has been changed after
 * it was entered (the decided date is later than the submitted date), as the invoice modal does.
 */
public final class CapitalizationInvoiceColumns {

    private CapitalizationInvoiceColumns() {
    }

    /** Join for the updater's username; append to the report's FROM (before WHERE). */
    public static final String JOIN = " LEFT JOIN tb_SystemUsers invUpd ON invUpd.userid = DCC.invoiceDecidedBy ";

    /** Raw values (SQL expressions) */
    public static final String NUMBER = "NULLIF(TRIM(DCC.invoiceNumber), '')";
    /** WayBill Number (AWB No), typed or generated at the proforma approval; shown as "AWB No" */
    public static final String WAYBILL_NUMBER = "NULLIF(TRIM(DCC.wayBillNumber), '')";
    public static final String SUBMITTED_AT = "DCC.invoiceSubmittedDate";
    public static final String SUBMITTED_BY = "DCC.invoiceSubmittedBy";
    public static final String UPDATED_AT =
            "(CASE WHEN DCC.invoiceDecidedDate > DCC.invoiceSubmittedDate THEN DCC.invoiceDecidedDate END)";
    public static final String UPDATED_BY =
            "(CASE WHEN DCC.invoiceDecidedDate > DCC.invoiceSubmittedDate THEN invUpd.username END)";

    private static final String DISPLAY_FORMAT = "'%d-%m-%Y %H:%i'";

    /** Grid columns, formatted for display; append to the SELECT list (each ends with ", "). */
    public static final String SELECT_DISPLAY =
            NUMBER + " AS invoiceNumber, "
            + WAYBILL_NUMBER + " AS wayBillNumber, "
            + "DATE_FORMAT(" + SUBMITTED_AT + ", " + DISPLAY_FORMAT + ") AS invoiceSubmittedDate, "
            + SUBMITTED_BY + " AS invoiceSubmittedBy, "
            + "DATE_FORMAT(" + UPDATED_AT + ", " + DISPLAY_FORMAT + ") AS invoiceUpdatedDate, "
            + UPDATED_BY + " AS invoiceUpdatedBy, ";

    /** Export columns, dates as timestamps (written as Excel dates); append to the SELECT list. */
    public static final String SELECT_RAW =
            NUMBER + " AS invoiceNumber, "
            + WAYBILL_NUMBER + " AS wayBillNumber, "
            + SUBMITTED_AT + " AS invoiceSubmittedDate, "
            + SUBMITTED_BY + " AS invoiceSubmittedBy, "
            + UPDATED_AT + " AS invoiceUpdatedDate, "
            + UPDATED_BY + " AS invoiceUpdatedBy, ";

    /** Field names (as the grid uses them) and export headers, in column order */
    public static final List<String> FIELDS = List.of(
            "invoiceNumber", "wayBillNumber", "invoiceSubmittedDate", "invoiceSubmittedBy", "invoiceUpdatedDate", "invoiceUpdatedBy");
    public static final List<String> HEADERS = List.of(
            "Invoice Number", "AWB No", "Invoice Submission Date", "Invoice Submitted By", "Last Invoice Update Date", "Invoice Updated By");

    /** Date fields (filtered by range, not by text) */
    public static final List<String> DATE_FIELDS = List.of("invoiceSubmittedDate", "invoiceUpdatedDate");

    /** Text filters: field -> SQL expression matched with LIKE (dates match their displayed text). */
    public static Map<String, String> searchableColumns() {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("invoiceNumber", NUMBER);
        columns.put("wayBillNumber", WAYBILL_NUMBER);
        columns.put("invoiceSubmittedDate", "DATE_FORMAT(" + SUBMITTED_AT + ", " + DISPLAY_FORMAT + ")");
        columns.put("invoiceSubmittedBy", SUBMITTED_BY);
        columns.put("invoiceUpdatedDate", "DATE_FORMAT(" + UPDATED_AT + ", " + DISPLAY_FORMAT + ")");
        columns.put("invoiceUpdatedBy", UPDATED_BY);
        return columns;
    }

    /**
     * Date-range conditions for the two invoice dates, read through {@code value} (a request key -> value lookup).
     * Accepts both key styles the page sends: {field}From / {field}To (the grid's column filter) and
     * {field}Start / {field}End (the Filter By dialog). Dates may be dd-MM-yyyy, yyyy-MM-dd or dd-MMM-yyyy; both ends inclusive.
     *
     * @return the conditions to append to the WHERE clause (each starting with " AND "); params are added in order
     */
    public static String dateRanges(Function<String, String> value, List<Object> params) {
        StringBuilder where = new StringBuilder();
        range(where, params, SUBMITTED_AT, first(value, "invoiceSubmittedDateFrom", "invoiceSubmittedDateStart"),
                first(value, "invoiceSubmittedDateTo", "invoiceSubmittedDateEnd"));
        range(where, params, UPDATED_AT, first(value, "invoiceUpdatedDateFrom", "invoiceUpdatedDateStart"),
                first(value, "invoiceUpdatedDateTo", "invoiceUpdatedDateEnd"));
        return where.toString();
    }

    private static void range(StringBuilder where, List<Object> params, String column, LocalDate from, LocalDate to) {
        if (from != null) {
            where.append(" AND DATE(").append(column).append(") >= ? ");
            params.add(from.toString());
        }
        if (to != null) {
            where.append(" AND DATE(").append(column).append(") <= ? ");
            params.add(to.toString());
        }
    }

    private static LocalDate first(Function<String, String> value, String... keys) {
        for (String key : keys) {
            LocalDate date = parse(value.apply(key));
            if (date != null) {
                return date;
            }
        }
        return null;
    }

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    /** dd-MMM-yyyy, as the Receiving Report's Filter By dialog sends it (e.g. 21-Dec-2026); month name in any case */
    private static final DateTimeFormatter DMMMY = new DateTimeFormatterBuilder().parseCaseInsensitive()
            .appendPattern("d-MMM-yyyy").toFormatter(Locale.ENGLISH);

    /** dd-MM-yyyy, yyyy-MM-dd or dd-MMM-yyyy (a time part, if any, is ignored); null when blank or unreadable */
    static LocalDate parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String date = text.trim().split("[ T]", 2)[0];
        try {
            if (date.length() > 4 && date.charAt(4) == '-') {
                return LocalDate.parse(date.substring(0, Math.min(10, date.length())));
            }
            return LocalDate.parse(date, date.matches(".*[A-Za-z].*") ? DMMMY : DMY);
        } catch (DateTimeParseException | StringIndexOutOfBoundsException e) {
            return null;
        }
    }
}
