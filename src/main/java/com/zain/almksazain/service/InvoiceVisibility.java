package com.zain.almksazain.service;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Awaiting-invoice journey: the invoice number is shown only to users of the AMU department and to
 * SuperAdministrators / Administrators (the same rule as WorkFlow-Management's AcceptanceInvoiceService).
 */
@Component
public class InvoiceVisibility {

    private static final Logger logger = LoggerFactory.getLogger(InvoiceVisibility.class);

    static final String INVOICE_DEPARTMENT = "AMU";
    static final Set<String> INVOICE_ROLES = Set.of("SUPERADMINISTRATOR", "ADMINISTRATOR");

    private final JdbcTemplate jdbcTemplate;

    public InvoiceVisibility(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** @param userId tb_SystemUsers.userid of the user viewing the page; anything that isn't one hides the invoice */
    public boolean canSeeInvoice(Object userId) {
        Integer id = toUserId(userId);
        if (id == null) {
            return false;
        }
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT d.departmentName, r.roleName FROM tb_SystemUsers u "
                            + "LEFT JOIN tb_Department d ON d.recordNo = u.departmentId "
                            + "LEFT JOIN tb_Access_Role r ON r.roleId = u.roleId WHERE u.userid = ?", id);
            if (rows.isEmpty()) {
                return false;
            }
            return canSeeInvoice(str(rows.get(0).get("departmentName")), str(rows.get(0).get("roleName")));
        } catch (RuntimeException e) {
            logger.error("Could not check whether user {} may see invoice numbers: {}", id, e.getMessage());
            return false;
        }
    }

    static boolean canSeeInvoice(String departmentName, String roleName) {
        return INVOICE_DEPARTMENT.equalsIgnoreCase(departmentName.trim())
                || INVOICE_ROLES.contains(roleName.trim().toUpperCase());
    }

    static Integer toUserId(Object value) {
        if (value instanceof Number n) {
            return n.intValue() > 0 ? n.intValue() : null;
        }
        if (value == null) {
            return null;
        }
        try {
            int id = Integer.parseInt(value.toString().trim());
            return id > 0 ? id : null;
        } catch (NumberFormatException e) {
            return null; // e.g. a username
        }
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }
}
