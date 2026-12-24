package com.zain.almksazain.utlities;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Function;

/**
 * The Receiving Report's "Received Date" column, the same date the Capitalization report shows: when the request
 * was received, i.e. when the last of its approved chains (one per scope) was received
 * (tb_AcceptanceRequest_Receipt.approvedDate). Empty for requests not received yet. Shared by
 * /reports/v2/acceptanceReport and the acceptance report export so the grid, its filters and the Excel file agree.
 */
public final class ReceivedDateColumn {

    private ReceivedDateColumn() {
    }

    /** Append to the report's FROM (before WHERE); a LEFT JOIN, so requests not yet received stay in the report. */
    public static final String JOIN = " LEFT JOIN ( "
            + "SELECT car.acceptanceRequestRecordNo, MAX(r.approvedDate) AS receivedDate "
            + "FROM tb_AcceptanceRequest_Receipt r "
            + "JOIN tb_Category_Approval_Requests car ON car.recordNo = r.categoryApprovalRequestId "
            + "WHERE r.approvalStatus = 'received' AND car.status = 'approved' AND car.received = 1 "
            + "GROUP BY car.acceptanceRequestRecordNo "
            + ") recv ON recv.acceptanceRequestRecordNo = DCC.recordNo ";

    public static final String FIELD = "receivedDate";
    public static final String HEADER = "Received Date";

    /** What the column's text filter matches, as for the report's Approval Date (e.g. 21-Dec-2026). */
    public static final String DISPLAY = "DATE_FORMAT(CAST(recv.receivedDate AS DATE),'%e-%b-%Y')";

    /** Grid: date and time (yyyy-MM-dd HH:mm:ss, no time zone), which the page formats; append to the SELECT list. */
    public static final String SELECT = "DATE_FORMAT(recv.receivedDate, '%Y-%m-%d %H:%i:%s') AS " + FIELD + ", ";

    /** Export: the timestamp, written as an Excel date and time; append to the SELECT list. */
    public static final String SELECT_RAW = "recv.receivedDate AS " + FIELD + ", ";

    /**
     * Date-range condition, read through {@code value} (a request key -> value lookup): receivedDateStart /
     * receivedDateEnd (the Filter By dialog) or receivedDateFrom / receivedDateTo. Both ends inclusive.
     *
     * @return the conditions to append to the WHERE clause (each starting with " AND "); params are added in order
     */
    public static String dateRange(Function<String, String> value, List<Object> params) {
        StringBuilder where = new StringBuilder();
        LocalDate from = first(value, "receivedDateStart", "receivedDateFrom");
        LocalDate to = first(value, "receivedDateEnd", "receivedDateTo");
        if (from != null) {
            where.append(" AND DATE(recv.receivedDate) >= ? ");
            params.add(from.toString());
        }
        if (to != null) {
            where.append(" AND DATE(recv.receivedDate) <= ? ");
            params.add(to.toString());
        }
        return where.toString();
    }

    private static LocalDate first(Function<String, String> value, String... keys) {
        for (String key : keys) {
            LocalDate date = CapitalizationInvoiceColumns.parse(value.apply(key));
            if (date != null) {
                return date;
            }
        }
        return null;
    }
}
