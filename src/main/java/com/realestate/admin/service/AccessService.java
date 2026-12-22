package com.realestate.admin.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Roles and permissions for dashboard admins.
 * Tables are created here with plain SQL (no JPA entities, so hibernate ddl validation is unaffected).
 * An admin with no role keeps full access, so introducing roles never locks anyone out.
 */
@Service
public class AccessService {

    private static final Logger log = LoggerFactory.getLogger(AccessService.class);

    /** Permission modules: key, label, sidebar-visible. Each has ".view" and ".manage". */
    public static final Map<String, String> MODULES = new LinkedHashMap<>();
    static {
        MODULES.put("dashboard", "لوحة التحكم");
        MODULES.put("estates", "العقارات");
        MODULES.put("requests", "الطلبات");
        MODULES.put("wa", "سجلات الواتساب");
        MODULES.put("offers", "العروض والخدمات");
        MODULES.put("users", "المستخدمون");
        MODULES.put("reports", "التقارير");
        MODULES.put("notifications", "الإشعارات");
        MODULES.put("vault", "ذاكرة العقار");
        MODULES.put("matches", "المطابقة الذكية");
        MODULES.put("settings", "الإعدادات");
        MODULES.put("access", "الأدوار والمشرفون");
    }

    /** URL prefix to module. Longest prefix wins. Anything not listed stays open to every signed-in admin. */
    private static final String[][] PREFIXES = {
        {"/vault/matches", "matches"}, {"/vault", "vault"}, {"/dashboard", "dashboard"},
        {"/estates", "estates"}, {"/requests", "requests"}, {"/wa", "wa"}, {"/offers", "offers"}, {"/users", "users"},
        {"/property-reports", "reports"}, {"/reports", "reports"}, {"/notifications", "notifications"},
        {"/settings", "settings"}, {"/access", "access"}
    };

    private static final class Cached {
        final boolean full;
        final Set<String> perms;
        final long at = System.currentTimeMillis();
        Cached(boolean full, Set<String> perms) { this.full = full; this.perms = perms; }
    }

    /** MySQL tinyint(1) arrives as Boolean from the driver, other flag columns as Number. */
    private static boolean truthy(Object o) {
        if (o instanceof Boolean b) return b;
        return o instanceof Number n && n.intValue() == 1;
    }

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final Map<Long, Cached> cache = new ConcurrentHashMap<>();

    public AccessService(JdbcTemplate jdbc, PasswordEncoder encoder) {
        this.jdbc = jdbc;
        this.encoder = encoder;
    }

    // ------------------------------------------------------------------ schema

    @PostConstruct
    public void ensureSchema() {
        try {
            jdbc.execute("create table if not exists dash_roles (id bigint unsigned not null auto_increment primary key,"
                    + " name varchar(120) not null, description varchar(255) null, is_super tinyint(1) not null default 0,"
                    + " created_at datetime null, updated_at datetime null) engine=InnoDB default charset=utf8mb4");
            jdbc.execute("create table if not exists dash_role_permissions (role_id bigint unsigned not null,"
                    + " permission varchar(60) not null, primary key (role_id, permission)) engine=InnoDB default charset=utf8mb4");
            jdbc.execute("create table if not exists dash_admin_role (admin_id bigint not null primary key,"
                    + " role_id bigint unsigned not null) engine=InnoDB default charset=utf8mb4");
            Long n = jdbc.queryForObject("select count(*) from dash_roles", Long.class);
            if (n != null && n == 0) seed();
        } catch (RuntimeException e) {
            log.warn("access schema setup failed (create the dash_* tables manually): {}", e.getMessage());
        }
    }

    private void seed() {
        long full = createRole("مدير عام", "صلاحيات كاملة على كل الأقسام", true, new ArrayList<>());
        List<String> sup = new ArrayList<>();
        for (String m : new String[] {"dashboard", "estates", "offers", "users", "reports", "notifications", "vault", "matches"}) {
            sup.add(m + ".view"); sup.add(m + ".manage");
        }
        sup.add("settings.view");
        createRole("مشرف", "إدارة العمل اليومي دون الإعدادات والأدوار", false, sup);
        createRole("مدخل بيانات", "عرض وتعديل العقارات والعروض فقط", false,
                List.of("dashboard.view", "estates.view", "estates.manage", "offers.view", "offers.manage"));
        List<String> view = new ArrayList<>();
        for (String m : new String[] {"dashboard", "estates", "offers", "users", "reports", "vault", "matches"}) view.add(m + ".view");
        createRole("مشاهد", "عرض فقط دون أي تعديل", false, view);
        log.info("seeded default dashboard roles (super role id {})", full);
    }

    // ------------------------------------------------------------------ checks

    public static String moduleFor(String path) {
        String best = null; int len = -1;
        for (String[] p : PREFIXES) {
            if ((path.equals(p[0]) || path.startsWith(p[0] + "/")) && p[0].length() > len) { best = p[1]; len = p[0].length(); }
        }
        return best;
    }

    public static String required(String method, String path) {
        if (path.equals("/access/denied")) return null;
        String m = moduleFor(path);
        if (m == null) return null;
        boolean read = "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);
        return m + (read ? ".view" : ".manage");
    }

    public Long currentAdminId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AdminPrincipal p) {
            Object id = p.getAdmin().getId();
            return id == null ? null : Long.valueOf(String.valueOf(id));
        }
        return null;
    }

    private Cached load(long adminId) {
        Cached c = cache.get(adminId);
        if (c != null && System.currentTimeMillis() - c.at < 30_000) return c;
        Cached fresh;
        try {
            List<Map<String, Object>> r = jdbc.queryForList(
                    "select r.id, r.is_super from dash_admin_role ar join dash_roles r on r.id = ar.role_id where ar.admin_id = ?", adminId);
            if (r.isEmpty()) fresh = new Cached(true, new HashSet<>());      // legacy admin: full access
            else {
                boolean sup = truthy(r.get(0).get("is_super"));
                Set<String> perms = new HashSet<>();
                if (!sup) {
                    for (Map<String, Object> p : jdbc.queryForList(
                            "select permission from dash_role_permissions where role_id = ?", r.get(0).get("id"))) {
                        perms.add(String.valueOf(p.get("permission")));
                    }
                }
                fresh = new Cached(sup, perms);
            }
        } catch (RuntimeException e) {
            fresh = new Cached(true, new HashSet<>());                        // tables missing: do not lock anyone out
        }
        cache.put(adminId, fresh);
        return fresh;
    }

    public boolean allowed(long adminId, String perm) {
        if (perm == null) return true;
        Cached c = load(adminId);
        if (c.full) return true;
        if (c.perms.contains(perm)) return true;
        return perm.endsWith(".view") && c.perms.contains(perm.replace(".view", ".manage"));
    }

    /** For templates: ${@accessService.can('vault.view')} */
    public boolean can(String perm) {
        Long id = currentAdminId();
        return id == null || allowed(id, perm);
    }

    public void clearCache() { cache.clear(); }

    // ------------------------------------------------------------------ roles

    public List<Map<String, Object>> roles() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select r.id, r.name, r.description, r.is_super,"
              + " (select count(*) from dash_role_permissions p where p.role_id = r.id) as perm_count,"
              + " (select count(*) from dash_admin_role a where a.role_id = r.id) as admin_count"
              + " from dash_roles r order by r.id")) {
            Map<String, Object> o = new LinkedHashMap<>(r);
            o.put("super", truthy(r.get("is_super")));
            out.add(o);
        }
        return out;
    }

    public Map<String, Object> role(long id) {
        List<Map<String, Object>> r = jdbc.queryForList("select id, name, description, is_super from dash_roles where id = ?", id);
        if (r.isEmpty()) return null;
        Map<String, Object> o = new LinkedHashMap<>(r.get(0));
        o.put("super", truthy(r.get(0).get("is_super")));
        Set<String> perms = new HashSet<>();
        for (Map<String, Object> p : jdbc.queryForList("select permission from dash_role_permissions where role_id = ?", id)) {
            perms.add(String.valueOf(p.get("permission")));
        }
        o.put("perms", perms);
        return o;
    }

    private static List<String> clean(Collection<String> in) {
        Set<String> out = new HashSet<>();
        if (in != null) for (String p : in) {
            String[] t = p == null ? new String[0] : p.split("\\.");
            if (t.length == 2 && MODULES.containsKey(t[0]) && (t[1].equals("view") || t[1].equals("manage"))) {
                out.add(p);
                if (t[1].equals("manage")) out.add(t[0] + ".view");      // manage implies view
            }
        }
        return new ArrayList<>(out);
    }

    public long createRole(String name, String description, boolean sup, Collection<String> perms) {
        Timestamp now = new Timestamp(System.currentTimeMillis());
        jdbc.update("insert into dash_roles (name, description, is_super, created_at, updated_at) values (?,?,?,?,?)",
                name, description, sup ? 1 : 0, now, now);
        Long id = jdbc.queryForObject("select last_insert_id()", Long.class);
        setPerms(id, perms);
        clearCache();
        return id;
    }

    public void updateRole(long id, String name, String description, boolean sup, Collection<String> perms) {
        jdbc.update("update dash_roles set name = ?, description = ?, is_super = ?, updated_at = ? where id = ?",
                name, description, sup ? 1 : 0, new Timestamp(System.currentTimeMillis()), id);
        setPerms(id, perms);
        clearCache();
    }

    private void setPerms(long id, Collection<String> perms) {
        jdbc.update("delete from dash_role_permissions where role_id = ?", id);
        for (String p : clean(perms)) jdbc.update("insert into dash_role_permissions (role_id, permission) values (?, ?)", id, p);
    }

    /** Returns null when deleted, otherwise the reason it was refused. */
    public String deleteRole(long id) {
        Long used = jdbc.queryForObject("select count(*) from dash_admin_role where role_id = ?", Long.class, id);
        if (used != null && used > 0) return "الدور مسند إلى " + used + " مشرف. غيّر أدوارهم أولًا.";
        jdbc.update("delete from dash_role_permissions where role_id = ?", id);
        jdbc.update("delete from dash_roles where id = ?", id);
        clearCache();
        return null;
    }

    // ------------------------------------------------------------------ admins

    private static Map<String, Object> low(Map<String, Object> row) {
        Map<String, Object> m = new HashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) m.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        return m;
    }

    public List<Map<String, Object>> admins() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> raw : jdbc.queryForList(
                "select a.*, r.id as dr_id, r.name as dr_name, r.is_super as dr_super from admins a"
              + " left join dash_admin_role ar on ar.admin_id = a.id left join dash_roles r on r.id = ar.role_id order by a.id")) {
            Map<String, Object> m = low(raw);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", m.get("id"));
            o.put("name", m.get("name"));
            o.put("email", m.get("email"));
            o.put("phone", m.get("phone"));
            o.put("createdAt", m.get("created_at") == null ? "—" : m.get("created_at").toString().substring(0, 10));
            o.put("roleId", m.get("dr_id"));
            o.put("roleName", m.get("dr_name"));
            o.put("full", m.get("dr_id") == null || truthy(m.get("dr_super")));
            out.add(o);
        }
        return out;
    }

    public void assignRole(long adminId, Long roleId) {
        if (roleId == null) jdbc.update("delete from dash_admin_role where admin_id = ?", adminId);
        else jdbc.update("insert into dash_admin_role (admin_id, role_id) values (?, ?) on duplicate key update role_id = values(role_id)", adminId, roleId);
        clearCache();
    }

    public void resetPassword(long adminId, String password) {
        jdbc.update("update admins set password = ? where id = ?", encoder.encode(password), adminId);
    }

    /** Creates an admin row from the table's real columns. Returns an error message, or null on success. */
    public String createAdmin(String name, String email, String phone, String password, Long roleId) {
        if (name == null || name.isBlank() || email == null || email.isBlank()) return "الاسم والبريد مطلوبان";
        if (password == null || password.length() < 8) return "كلمة المرور يجب ألا تقل عن 8 أحرف";
        Long dup = jdbc.queryForObject("select count(*) from admins where email = ?", Long.class, email.trim());
        if (dup != null && dup > 0) return "البريد مستخدم لمشرف آخر";
        List<Map<String, Object>> cols = jdbc.queryForList(
                "select column_name as n, is_nullable as nullable, data_type as t, column_type as ct, column_default as d, extra as x"
              + " from information_schema.columns where table_schema = database() and table_name = 'admins'");
        List<String> names = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        Timestamp now = new Timestamp(System.currentTimeMillis());
        for (Map<String, Object> c : cols) {
            String n = String.valueOf(c.get("n"));
            String key = n.toLowerCase(Locale.ROOT);
            String extra = String.valueOf(c.get("x")).toLowerCase(Locale.ROOT);
            boolean nullable = "YES".equalsIgnoreCase(String.valueOf(c.get("nullable")));
            boolean hasDefault = c.get("d") != null;
            String type = String.valueOf(c.get("t")).toLowerCase(Locale.ROOT);
            String ctype = String.valueOf(c.get("ct")).toLowerCase(Locale.ROOT);
            Object v;
            switch (key) {
                case "id":
                    if (extra.contains("auto_increment")) continue;
                    if (type.contains("int")) {
                        Long next = jdbc.queryForObject("select coalesce(max(id), 0) + 1 from admins", Long.class);
                        v = next == null ? 1L : next;
                    } else if (type.contains("char")) {
                        v = java.util.UUID.randomUUID().toString();
                    } else {
                        return "نوع العمود id في جدول admins غير مدعوم: " + type;
                    }
                    break;
                case "name": v = name.trim(); break;
                case "email": v = email.trim(); break;
                case "phone": v = phone == null ? "" : phone.trim(); break;
                case "password": v = encoder.encode(password); break;
                case "created_at": case "updated_at": v = now; break;
                case "is_active": case "active": case "enabled": case "status":
                    if (type.equals("enum") || type.contains("char")) v = ctype.contains("'active'") || type.contains("char") ? "active" : null;
                    else v = 1;
                    if (v == null) continue;
                    break;
                default:
                    if (nullable || hasDefault || extra.contains("auto_increment") || extra.contains("generated")) continue;
                    return "العمود الإلزامي «" + n + "» في جدول admins لا أعرف قيمته. أرسل بنية الجدول وسأضبط النموذج.";
            }
            names.add("`" + n + "`");
            vals.add(v);
        }
        StringBuilder ph = new StringBuilder();
        for (int i = 0; i < names.size(); i++) ph.append(i == 0 ? "?" : ",?");
        jdbc.update("insert into admins (" + String.join(",", names) + ") values (" + ph + ")", vals.toArray());
        Long id = jdbc.queryForObject("select id from admins where email = ?", Long.class, email.trim());
        if (id != null && roleId != null) assignRole(id, roleId);
        return null;
    }
}
