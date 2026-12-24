package com.zain.almksazain.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class InvoiceVisibilityTest {

    @Test
    void amuDepartmentAndAdminRolesSeeTheInvoice() {
        assertTrue(InvoiceVisibility.canSeeInvoice("AMU", "Approvers"));
        assertTrue(InvoiceVisibility.canSeeInvoice("amu ", ""));
        assertTrue(InvoiceVisibility.canSeeInvoice("Finance", "SuperAdministrator"));
        assertTrue(InvoiceVisibility.canSeeInvoice("", "Administrator"));
        assertFalse(InvoiceVisibility.canSeeInvoice("Finance", "Approvers"));
        assertFalse(InvoiceVisibility.canSeeInvoice("", "Bot"));
    }

    @Test
    void onlyAUserIdIdentifiesTheViewer() {
        assertEquals(16, InvoiceVisibility.toUserId("16"));
        assertEquals(16, InvoiceVisibility.toUserId(16L));
        assertNull(InvoiceVisibility.toUserId("john.doe"));
        assertNull(InvoiceVisibility.toUserId(""));
        assertNull(InvoiceVisibility.toUserId("0"));
        assertNull(InvoiceVisibility.toUserId(null));
    }

    @Test
    void looksTheUserUp() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> row = new HashMap<>();
        row.put("departmentName", "AMU");
        row.put("roleName", null);
        when(jdbc.queryForList(anyString(), eq(16))).thenReturn(List.of(row));
        InvoiceVisibility visibility = new InvoiceVisibility(jdbc);

        assertTrue(visibility.canSeeInvoice(16L));
        assertFalse(visibility.canSeeInvoice(null));
        verify(jdbc, never()).queryForList(anyString(), eq((Object) null));
    }
}
