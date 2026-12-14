package com.realestate.admin.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads and manages the "ذاكرة العقار" (vault_items) table with plain SQL.
 * No JPA entity on purpose: the table belongs to the Laravel app and
 * hibernate ddl validation must not depend on it.
 */
@Service
public class VaultService {

    private static final ZoneId RIYADH = ZoneId.of("Asia/Riyadh");
    private static final String OPEN_STATUSES = "('new','active','negotiating')";

    public static final Map<String, String> STATUS = new LinkedHashMap<>();
    public static final Map<String, String> PURPOSE = new LinkedHashMap<>();
    public static final Map<String, String> USAGE = new LinkedHashMap<>();
    public static final Map<String, String> KIND = new LinkedHashMap<>();
    public static final Map<String, String> ROLE = new LinkedHashMap<>();
    public static final Map<String, String> DIRECTION = new LinkedHashMap<>();

    static {
        STATUS.put("new", "جديد");
        STATUS.put("active", "نشط");
        STATUS.put("negotiating", "قيد التفاوض");
        STATUS.put("closed", "مغلق");
        STATUS.put("archived", "مؤرشف");

        PURPOSE.put("sale", "بيع");
        PURPOSE.put("rent", "إيجار");

        USAGE.put("residential", "سكني");
        USAGE.put("commercial", "تجاري");
        USAGE.put("residential_commercial", "سكني تجاري");

        KIND.put("offer", "عقار");
        KIND.put("request", "طلب عميل");

        ROLE.put("client", "عميل");
        ROLE.put("owner", "مالك");
        ROLE.put("owner_agent", "وكيل المالك");
        ROLE.put("broker", "وسيط");
        ROLE.put("office", "مكتب عقاري");
        ROLE.put("marketing_company", "شركة تسويق");
        ROLE.put("developer", "مطوّر");
        ROLE.put("financier", "ممول");

        DIRECTION.put("north", "شمالية");
        DIRECTION.put("south", "جنوبية");
        DIRECTION.put("east", "شرقية");
        DIRECTION.put("west", "غربية");
    }

    private static final String COLS =
            "select v.id, v.user_id, v.kind, v.status, v.purpose, v.usage_type, v.category_id, v.region_id, v.city_id,"
          + " v.district_ids, v.area_min, v.area_max, v.price_min, v.price_max, v.is_negotiable, v.streets, v.facades,"
          + " v.client_name, v.client_phone, v.client_role, v.follow_up_at, v.notes, v.created_at, v.updated_at,"
          + " u.name as broker_name, u.phone as broker_phone,"
          + " coalesce(c.name_ar, c.name) as category_name, r.name_ar as region_name, ci.name_ar as city_name";

    private static final String JOINS =
            " from vault_items v"
          + " left join users u on u.id = v.user_id"
          + " left join categories c on c.id = v.category_id"
          + " left join regions_lite r on r.region_id = v.region_id"
          + " left join cities_lite ci on ci.city_id = v.city_id";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    public VaultService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ helpers

    public boolean tableExists() {
        try {
            Long n = jdbc.queryForObject(
                    "select count(*) from information_schema.tables where table_schema = database() and table_name = 'vault_items'",
                    Long.class);
            return n != null && n > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }

    private static String text(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String day(Object o) {
        String s = text(o);
        if (s == null) return null;
        return s.length() >= 10 ? s.substring(0, 10) : s;
    }

    private static String money(Object o) {
        if (o == null) return null;
        DecimalFormat f = new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US));
        return f.format(new BigDecimal(o.toString()));
    }

    private static String range(Object min, Object max, String unit) {
        String a = money(min);
        String b = money(max);
        if (a == null && b == null) return "—";
        if (a != null && b != null && !a.equals(b)) return a + " – " + b + unit;
        return (a != null ? a : b) + unit;
    }

    private static String percent(long part, long total) {
        if (total <= 0) return "0.0";
        return String.format(Locale.US, "%.1f", part * 100.0 / total);
    }

    private List<Object> jsonList(Object json) {
        String s = text(json);
        if (s == null) return new ArrayList<>();
        try {
            List<Object> list = mapper.readValue(s, new TypeReference<List<Object>>() { });
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private Map<String, String> districtNames(Set<String> ids) {
        Map<String, String> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        List<String> list = new ArrayList<>(ids);
        if (list.size() > 500) list = list.subList(0, 500);
        StringBuilder ph = new StringBuilder();
        for (int i = 0; i < list.size(); i++) ph.append(i == 0 ? "?" : ",?");
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select district_id, name_ar from districts_lite where district_id in (" + ph + ")",
                list.toArray());
        for (Map<String, Object> r : rows) {
            out.put(String.valueOf(r.get("district_id")), String.valueOf(r.get("name_ar")));
        }
        return out;
    }

    private List<Map<String, Object>> decorate(List<Map<String, Object>> raw) {
        Set<String> ids = new LinkedHashSet<>();
        for (Map<String, Object> m : raw) {
            for (Object o : jsonList(m.get("district_ids"))) ids.add(String.valueOf(o));
        }
        Map<String, String> names = districtNames(ids);
        LocalDate today = LocalDate.now(RIYADH);

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : raw) {
            Map<String, Object> row = new LinkedHashMap<>();
            String status = text(m.get("status"));
            String kind = text(m.get("kind"));
            String purpose = text(m.get("purpose"));
            String usage = text(m.get("usage_type"));
            String role = text(m.get("client_role"));
            String followUp = day(m.get("follow_up_at"));

            List<String> districtList = new ArrayList<>();
            for (Object o : jsonList(m.get("district_ids"))) {
                String id = String.valueOf(o);
                districtList.add(names.getOrDefault(id, id));
            }
            List<String> facades = new ArrayList<>();
            for (Object o : jsonList(m.get("facades"))) {
                String k = String.valueOf(o);
                facades.add(DIRECTION.getOrDefault(k, k));
            }
            List<String> streets = new ArrayList<>();
            for (Object o : jsonList(m.get("streets"))) {
                if (o instanceof Map) {
                    Map<?, ?> st = (Map<?, ?>) o;
                    String dir = String.valueOf(st.get("direction"));
                    String w = st.get("width") == null ? "" : " " + st.get("width") + " م";
                    streets.add(DIRECTION.getOrDefault(dir, dir) + w);
                }
            }

            boolean overdue = false;
            if (followUp != null && status != null && "new,active,negotiating".contains(status)) {
                try {
                    overdue = LocalDate.parse(followUp).isBefore(today);
                } catch (RuntimeException ignored) {
                    overdue = false;
                }
            }

            String phoneDigits = text(m.get("client_phone")) == null
                    ? null : text(m.get("client_phone")).replaceAll("[^0-9]", "");

            Object neg = m.get("is_negotiable");
            String negotiable = neg == null ? "غير محدد"
                    : ((neg instanceof Boolean ? (Boolean) neg : num(neg) == 1) ? "قابل للتفاوض" : "غير قابل للتفاوض");

            row.put("id", num(m.get("id")));
            row.put("userId", m.get("user_id") == null ? null : num(m.get("user_id")));
            row.put("kind", kind);
            row.put("kindLabel", KIND.getOrDefault(kind, kind));
            row.put("status", status);
            row.put("statusLabel", STATUS.getOrDefault(status, status));
            row.put("purposeLabel", PURPOSE.getOrDefault(purpose, purpose == null ? "—" : purpose));
            row.put("usageLabel", usage == null ? "—" : USAGE.getOrDefault(usage, usage));
            row.put("category", text(m.get("category_name")) == null ? "—" : text(m.get("category_name")));
            row.put("region", text(m.get("region_name")) == null ? "—" : text(m.get("region_name")));
            row.put("city", text(m.get("city_name")) == null ? "—" : text(m.get("city_name")));
            row.put("districts", districtList.isEmpty() ? "—" : String.join("، ", districtList));
            row.put("districtCount", districtList.size());
            row.put("area", range(m.get("area_min"), m.get("area_max"), " م²"));
            row.put("price", range(m.get("price_min"), m.get("price_max"), " ريال"));
            row.put("negotiable", negotiable);
            row.put("facades", facades.isEmpty() ? "—" : String.join("، ", facades));
            row.put("streets", streets.isEmpty() ? "—" : String.join("، ", streets));
            row.put("brokerName", text(m.get("broker_name")) == null ? "—" : text(m.get("broker_name")));
            row.put("brokerPhone", text(m.get("broker_phone")));
            row.put("clientName", text(m.get("client_name")));
            row.put("clientPhone", text(m.get("client_phone")));
            row.put("clientWa", Phones.wa(text(m.get("client_phone"))));
            row.put("clientRole", role == null ? null : ROLE.getOrDefault(role, role));
            row.put("followUp", followUp);
            row.put("overdue", overdue);
            row.put("notes", text(m.get("notes")));
            row.put("created", day(m.get("created_at")));
            row.put("updated", day(m.get("updated_at")));
            out.add(row);
        }
        return out;
    }

    // ------------------------------------------------------------------ records

    public Map<String, Object> search(String q, String status, String kind, String purpose,
                                      Long categoryId, Long regionId, String due, String sort,
                                      int page, int size, String created, String from, String to) {
        StringBuilder where = new StringBuilder(" where 1=1");
        List<Object> args = new ArrayList<>();

        if (status != null && STATUS.containsKey(status)) {
            where.append(" and v.status = ?");
            args.add(status);
        }
        if (kind != null && KIND.containsKey(kind)) {
            where.append(" and v.kind = ?");
            args.add(kind);
        }
        if (purpose != null && PURPOSE.containsKey(purpose)) {
            where.append(" and v.purpose = ?");
            args.add(purpose);
        }
        if (categoryId != null) {
            where.append(" and v.category_id = ?");
            args.add(categoryId);
        }
        if (regionId != null) {
            where.append(" and v.region_id = ?");
            args.add(regionId);
        }
        if ("overdue".equals(due)) {
            where.append(" and v.follow_up_at < curdate() and v.status in ").append(OPEN_STATUSES);
        } else if ("today".equals(due)) {
            where.append(" and v.follow_up_at = curdate() and v.status in ").append(OPEN_STATUSES);
        } else if ("week".equals(due)) {
            where.append(" and v.follow_up_at between curdate() and date_add(curdate(), interval 6 day)")
                 .append(" and v.status in ").append(OPEN_STATUSES);
        }
        if ("today".equals(created)) {
            where.append(" and date(v.created_at) = curdate()");
        } else if ("yesterday".equals(created)) {
            where.append(" and date(v.created_at) = date_sub(curdate(), interval 1 day)");
        } else if ("week".equals(created)) {
            where.append(" and v.created_at >= date_sub(curdate(), interval 6 day)");
        } else if ("month".equals(created)) {
            where.append(" and date_format(v.created_at, '%Y-%m') = date_format(curdate(), '%Y-%m')");
        } else if ("30".equals(created)) {
            where.append(" and v.created_at >= date_sub(curdate(), interval 29 day)");
        } else if ("90".equals(created)) {
            where.append(" and v.created_at >= date_sub(curdate(), interval 89 day)");
        } else if ("year".equals(created)) {
            where.append(" and year(v.created_at) = year(curdate())");
        }
        if (from != null && from.matches("\\d{4}-\\d{2}-\\d{2}")) {
            where.append(" and date(v.created_at) >= ?");
            args.add(from);
        }
        if (to != null && to.matches("\\d{4}-\\d{2}-\\d{2}")) {
            where.append(" and date(v.created_at) <= ?");
            args.add(to);
        }
        String term = text(q);
        if (term != null) {
            String like = "%" + term + "%";
            where.append(" and (v.client_name like ? or v.client_phone like ? or v.notes like ?"
                    + " or u.name like ? or u.phone like ? or c.name_ar like ? or ci.name_ar like ? or r.name_ar like ?)");
            for (int i = 0; i < 8; i++) args.add(like);
        }

        String order;
        if ("old".equals(sort)) {
            order = " order by v.id asc";
        } else if ("follow".equals(sort)) {
            order = " order by v.follow_up_at is null, v.follow_up_at asc, v.id desc";
        } else {
            order = " order by v.id desc";
        }

        long total = count("select count(*)" + JOINS + where, args.toArray());
        int pageSize = Math.max(1, size);
        int pages = (int) Math.max(1, (total + pageSize - 1) / pageSize);
        int p = Math.min(Math.max(0, page), pages - 1);

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add(p * pageSize);
        List<Map<String, Object>> raw = jdbc.queryForList(
                COLS + JOINS + where + order + " limit ? offset ?", pageArgs.toArray());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rows", decorate(raw));
        res.put("total", total);
        res.put("page", p);
        res.put("pages", pages);
        res.put("first", p == 0);
        res.put("last", p >= pages - 1);
        return res;
    }

    public Map<String, Object> details(long id) {
        List<Map<String, Object>> raw = jdbc.queryForList(COLS + JOINS + " where v.id = ?", id);
        if (raw.isEmpty()) return null;
        return decorate(raw).get(0);
    }

    public boolean updateStatus(long id, String status, LocalDate followUp) {
        if (status == null || !STATUS.containsKey(status)) return false;
        int n = jdbc.update(
                "update vault_items set status = ?, follow_up_at = ?, updated_at = now() where id = ?",
                status, followUp == null ? null : java.sql.Date.valueOf(followUp), id);
        return n > 0;
    }

    public boolean delete(long id) {
        return jdbc.update("delete from vault_items where id = ?", id) > 0;
    }

    /** Categories that have records, with counts: used for the quick filter chips. */
    public List<Map<String, Object>> categoryCounts() {
        try {
            return jdbc.queryForList("select v.category_id as id, coalesce(c.name_ar, c.name, 'غير محدد') as label, count(*) as n"
                    + " from vault_items v left join categories c on c.id = v.category_id"
                    + " group by v.category_id, label order by n desc");
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    public List<Map<String, Object>> categoryOptions() {
        return jdbc.queryForList("select id, coalesce(name_ar, name) as label from categories order by label");
    }

    public List<Map<String, Object>> regionOptions() {
        return jdbc.queryForList("select region_id as id, name_ar as label from regions_lite order by name_ar");
    }

    // ------------------------------------------------------------------ dashboard

    private Map<String, Object> kpi(long cur, long prev, String suffix) {
        Map<String, Object> k = new LinkedHashMap<>();
        k.put("value", String.format(Locale.US, "%,d", cur));
        String delta;
        String tone;
        if (prev == 0) {
            delta = cur == 0 ? "لا تغيير" : "جديد";
            tone = cur == 0 ? "flat" : "up";
        } else {
            long pct = Math.round((cur - prev) * 100.0 / prev);
            delta = (pct > 0 ? "+" : "") + pct + "% " + suffix;
            tone = cur > prev ? "up" : (cur < prev ? "down" : "flat");
        }
        k.put("delta", delta);
        k.put("tone", tone);
        return k;
    }

    private List<Map<String, Object>> shareRows(List<Map<String, Object>> raw, long total, Map<String, String> labelMap) {
        long max = 0;
        for (Map<String, Object> r : raw) max = Math.max(max, num(r.get("n")));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : raw) {
            long n = num(r.get("n"));
            String label = text(r.get("label"));
            if (labelMap != null) label = labelMap.getOrDefault(label == null ? "" : label, label == null ? "غير محدد" : label);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("label", label == null ? "غير محدد" : label);
            o.put("n", n);
            o.put("pct", total == 0 ? 0 : Math.round(n * 100.0 / total));
            o.put("w", max == 0 ? 0 : Math.max(3, Math.round(n * 100.0 / max)));
            out.add(o);
        }
        return out;
    }

    public Map<String, Object> stats(int period) {
        Map<String, Object> s = new LinkedHashMap<>();
        LocalDate today = LocalDate.now(RIYADH);
        int p = period;
        int p2 = period * 2;

        // statuses (snapshot)
        Map<String, Long> byStatus = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("select status, count(*) as n from vault_items group by status")) {
            byStatus.put(String.valueOf(r.get("status")), num(r.get("n")));
        }
        long total = 0;
        for (long v : byStatus.values()) total += v;
        List<Map<String, Object>> stages = new ArrayList<>();
        for (Map.Entry<String, String> e : STATUS.entrySet()) {
            long n = byStatus.getOrDefault(e.getKey(), 0L);
            Map<String, Object> st = new LinkedHashMap<>();
            st.put("key", e.getKey());
            st.put("label", e.getValue());
            st.put("n", n);
            st.put("share", percent(n, total));
            stages.add(st);
        }
        s.put("total", total);
        s.put("stages", stages);
        s.put("negotiating", byStatus.getOrDefault("negotiating", 0L));
        s.put("requests", count("select count(*) from vault_items where kind = 'request'"));

        // period KPIs
        long users = count("select count(distinct user_id) from vault_items"
                + " where created_at >= date_sub(now(), interval ? day) or updated_at >= date_sub(now(), interval ? day)", p, p);
        long usersPrev = count("select count(distinct user_id) from vault_items"
                + " where (created_at >= date_sub(now(), interval ? day) and created_at < date_sub(now(), interval ? day))"
                + " or (updated_at >= date_sub(now(), interval ? day) and updated_at < date_sub(now(), interval ? day))", p2, p, p2, p);
        long created = count("select count(*) from vault_items where created_at >= date_sub(now(), interval ? day)", p);
        long createdPrev = count("select count(*) from vault_items where created_at >= date_sub(now(), interval ? day)"
                + " and created_at < date_sub(now(), interval ? day)", p2, p);
        long closed = count("select count(*) from vault_items where status = 'closed'"
                + " and updated_at >= date_sub(now(), interval ? day)", p);
        long closedPrev = count("select count(*) from vault_items where status = 'closed'"
                + " and updated_at >= date_sub(now(), interval ? day) and updated_at < date_sub(now(), interval ? day)", p2, p);

        s.put("kUsers", kpi(users, usersPrev, "عن الفترة السابقة"));
        s.put("kNew", kpi(created, createdPrev, "عن الفترة السابقة"));
        s.put("kClosed", kpi(closed, closedPrev, "عن الفترة السابقة"));
        double rate = created == 0 ? 0 : closed * 100.0 / created;
        double ratePrev = createdPrev == 0 ? 0 : closedPrev * 100.0 / createdPrev;
        Map<String, Object> kr = new LinkedHashMap<>();
        kr.put("value", String.format(Locale.US, "%.1f%%", rate));
        double diff = rate - ratePrev;
        kr.put("delta", Math.abs(diff) < 0.05 ? "دون تغيير يُذكر"
                : String.format(Locale.US, "%+.1f نقطة", diff));
        kr.put("tone", Math.abs(diff) < 0.05 ? "flat" : (diff > 0 ? "up" : "down"));
        s.put("kRate", kr);

        // weekly trend, 12 rolling 7-day buckets (index 0 = last 7 days)
        Map<Integer, Long> weekly = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select floor(datediff(curdate(), date(created_at)) / 7) as wk, count(*) as n from vault_items"
              + " where created_at >= date_sub(curdate(), interval 84 day) group by wk")) {
            int wk = (int) num(r.get("wk"));
            if (wk >= 0 && wk <= 11) weekly.put(wk, num(r.get("n")));
        }
        long maxWeek = 0;
        for (long v : weekly.values()) maxWeek = Math.max(maxWeek, v);
        List<Map<String, Object>> trend = new ArrayList<>();
        for (int wk = 11; wk >= 0; wk--) {
            long n = weekly.getOrDefault(wk, 0L);
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("v", n);
            b.put("h", maxWeek == 0 ? 0 : Math.max(n > 0 ? 3 : 0, Math.round(n * 150.0 / maxWeek)));
            b.put("current", wk == 0);
            trend.add(b);
        }
        s.put("trend", trend);

        // follow-ups
        s.put("fuOverdue", count("select count(*) from vault_items where follow_up_at < curdate() and status in " + OPEN_STATUSES));
        s.put("fuToday", count("select count(*) from vault_items where follow_up_at = curdate() and status in " + OPEN_STATUSES));
        s.put("fuWeek", count("select count(*) from vault_items where follow_up_at between curdate()"
                + " and date_add(curdate(), interval 6 day) and status in " + OPEN_STATUSES));

        Map<String, Long> perDay = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select follow_up_at as d, count(*) as n from vault_items"
              + " where follow_up_at between curdate() and date_add(curdate(), interval 27 day)"
              + " and status in " + OPEN_STATUSES + " group by follow_up_at")) {
            perDay.put(day(r.get("d")), num(r.get("n")));
        }
        long maxDay = 0;
        for (long v : perDay.values()) maxDay = Math.max(maxDay, v);
        int lead = (today.getDayOfWeek().getValue() + 1) % 7;   // week starts on Saturday
        List<Map<String, Object>> heat = new ArrayList<>();
        for (int i = 0; i < lead; i++) heat.add(heatCell(true, 0, 0, false));
        for (int d = 0; d < 28; d++) {
            long n = perDay.getOrDefault(today.plusDays(d).toString(), 0L);
            int level = 0;
            if (n > 0 && maxDay > 0) {
                double ratio = n * 1.0 / maxDay;
                level = ratio <= 0.25 ? 1 : (ratio <= 0.5 ? 2 : (ratio <= 0.75 ? 3 : 4));
            }
            heat.add(heatCell(false, n, level, d == 0));
        }
        while (heat.size() % 7 != 0) heat.add(heatCell(true, 0, 0, false));
        s.put("heat", heat);

        // composition
        long sale = count("select count(*) from vault_items where purpose = 'sale'");
        long rent = count("select count(*) from vault_items where purpose = 'rent'");
        long salePct = (sale + rent) == 0 ? 50 : Math.round(sale * 100.0 / (sale + rent));
        s.put("salePct", salePct);
        s.put("rentPct", 100 - salePct);
        s.put("donut", "conic-gradient(#2F6BFF 0 " + salePct + "%, #0E9F8E " + salePct + "% 100%)");

        s.put("usageRows", shareRows(jdbc.queryForList(
                "select coalesce(usage_type, '') as label, count(*) as n from vault_items group by label order by n desc"),
                total, USAGE));
        s.put("categoryRows", shareRows(jdbc.queryForList(
                "select coalesce(c.name_ar, c.name, 'غير محدد') as label, count(*) as n"
              + " from vault_items v left join categories c on c.id = v.category_id"
              + " group by label order by n desc limit 6"), total, null));
        s.put("regionRows", shareRows(jdbc.queryForList(
                "select coalesce(r.name_ar, 'غير محدد') as label, count(*) as n"
              + " from vault_items v left join regions_lite r on r.region_id = v.region_id"
              + " group by label order by n desc limit 6"), total, null));

        // adoption and depth
        long vaultUsers = count("select count(distinct user_id) from vault_items");
        long agents = 0;
        try {
            agents = count("select count(*) from agents");
        } catch (RuntimeException ignored) {
            agents = 0;
        }
        s.put("adoptUsers", vaultUsers);
        s.put("adoptAgents", agents);
        s.put("adoptPct", percent(vaultUsers, agents));
        s.put("adoptW", agents == 0 ? 0 : Math.min(100, Math.round(vaultUsers * 100.0 / agents)));

        Map<Integer, Long> depth = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select case when n = 1 then 1 when n <= 5 then 2 when n <= 20 then 3 else 4 end as b, count(*) as users"
              + " from (select user_id, count(*) as n from vault_items group by user_id) t group by b")) {
            depth.put((int) num(r.get("b")), num(r.get("users")));
        }
        String[] depthLabels = {"سجل واحد", "من 2 إلى 5", "من 6 إلى 20", "21 فأكثر"};
        long maxDepth = 0;
        for (long v : depth.values()) maxDepth = Math.max(maxDepth, v);
        List<Map<String, Object>> depthRows = new ArrayList<>();
        for (int b = 1; b <= 4; b++) {
            long n = depth.getOrDefault(b, 0L);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("label", depthLabels[b - 1]);
            d.put("n", n);
            d.put("w", maxDepth == 0 ? 0 : Math.max(n > 0 ? 3 : 0, Math.round(n * 100.0 / maxDepth)));
            depthRows.add(d);
        }
        s.put("depthRows", depthRows);
        return s;
    }

    private static Map<String, Object> heatCell(boolean blank, long v, int level, boolean today) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("blank", blank);
        c.put("v", v);
        c.put("cls", blank ? "blank" : ("heat-" + level + (today ? " today" : "")));
        return c;
    }
}
