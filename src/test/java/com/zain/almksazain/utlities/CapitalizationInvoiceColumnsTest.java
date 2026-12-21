package com.zain.almksazain.utlities;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class CapitalizationInvoiceColumnsTest {

    @Test
    void readsBothDateFormatsThePageSends() {
        assertEquals(LocalDate.of(2026, 12, 10), CapitalizationInvoiceColumns.parse("2026-12-10"));
        assertEquals(LocalDate.of(2026, 12, 10), CapitalizationInvoiceColumns.parse("10-12-2026"));
        assertEquals(LocalDate.of(2026, 12, 10), CapitalizationInvoiceColumns.parse("2026-12-10 00:00:00"));
        // Receiving Report's Filter By dialog (dateFormat dd-MMM-yyyy)
        assertEquals(LocalDate.of(2026, 12, 21), CapitalizationInvoiceColumns.parse("21-Dec-2026"));
        assertEquals(LocalDate.of(2026, 12, 1), CapitalizationInvoiceColumns.parse("01-DEC-2026"));
        assertEquals(LocalDate.of(2026, 12, 10), CapitalizationInvoiceColumns.parse("2026-12-10T08:30:00"));
        assertNull(CapitalizationInvoiceColumns.parse("31-Foo-2026"));
        assertNull(CapitalizationInvoiceColumns.parse(""));
        assertNull(CapitalizationInvoiceColumns.parse(null));
        assertNull(CapitalizationInvoiceColumns.parse("not a date"));
    }

    @Test
    void gridKeysFilterTheSubmissionDate() {
        Map<String, String> request = Map.of("invoiceSubmittedDateFrom", "2026-12-01", "invoiceSubmittedDateTo", "2026-12-10");
        List<Object> params = new ArrayList<>();
        String where = CapitalizationInvoiceColumns.dateRanges(request::get, params);
        assertEquals(" AND DATE(DCC.invoiceSubmittedDate) >= ? "
                + " AND DATE(DCC.invoiceSubmittedDate) <= ? ", where);
        assertEquals(List.of("2026-12-01", "2026-12-10"), params);
    }

    @Test
    void dialogKeysFilterTheUpdateDateAndKeepEarlierParams() {
        Map<String, String> request = Map.of("invoiceUpdatedDateStart", "10-12-2026");
        List<Object> params = new ArrayList<>(List.of("PO-1"));
        String where = CapitalizationInvoiceColumns.dateRanges(request::get, params);
        assertEquals(" AND DATE(" + CapitalizationInvoiceColumns.UPDATED_AT + ") >= ? ", where);
        assertEquals(List.of("PO-1", "2026-12-10"), params);
    }

    @Test
    void noDatesNoConditions() {
        List<Object> params = new ArrayList<>();
        assertEquals("", CapitalizationInvoiceColumns.dateRanges(k -> null, params));
        assertTrue(params.isEmpty());
    }

    @Test
    void columnsHeadersAndFiltersLineUp() {
        assertEquals(CapitalizationInvoiceColumns.FIELDS.size(), CapitalizationInvoiceColumns.HEADERS.size());
        assertEquals(CapitalizationInvoiceColumns.FIELDS, List.copyOf(CapitalizationInvoiceColumns.searchableColumns().keySet()));
        for (String field : CapitalizationInvoiceColumns.FIELDS) {
            assertTrue(CapitalizationInvoiceColumns.SELECT_DISPLAY.contains(" AS " + field + ","), field);
            assertTrue(CapitalizationInvoiceColumns.SELECT_RAW.contains(" AS " + field + ","), field);
        }
    }
}
