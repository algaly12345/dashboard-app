package com.realestate.admin.service;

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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Admin view over the app's estate_requests table. The table belongs to Laravel and its exact columns are not
 * assumed: each field is found from a list of likely names, and filters are offered only for fields that exist.
 */
@Service
public class RequestService {

    private static final String[] PURPOSE = {"advertisement_type", "purpose", "request_type", "type"};
    private static final String[] CATEGORY = {"category_id"};
    private static final String[] CITY = {"city_id", "city", "city_name"};
    private static final String[] STATUS = {"status", "state"};
    private static final String[] CREATED = {"created_at"};
    private static final String[] USER = {"user_id"};
    private static final String[] NAME = {"name", "full_name", "client_name"};
    private static final String[] PHONE = {"phone", "mobile", "contact_phone"};
    private static final String[] NOTES = {"description", "details", "notes", "note", "comment", "title"};
    private static final String[] PRICE = {"price", "budget"};
    private static final String[] PMIN = {"price_min", "price_from", "min_price", "from_price", "budget_min"};
    private static final String[] PMAX = {"price_max", "price_to", "max_price", "to_price", "budget_max"};
    private static final String[] AREA = {"area", "space", "size"};
    private static final String[] AMIN = {"area_min", "area_from", "min_area", "space_from", "from_area"};
    private static final String[] AMAX = {"area_max", "area_to", "max_area", "space_to", "to_area"};

    private static final ZoneId RIYADH = ZoneId.of("Asia/Riyadh");

    private final JdbcTemplate jdbc;
    private final VaultMatchService matches;
    private volatile Map<String, String> cols;      // lower-case -> real column name

    public RequestService(JdbcTemplate jdbc, VaultMatchService matches) {
        this.jdbc = jdbc;
        this.matches = matches;
    }

    // ------------------------------------------------------------------ schema

    private Map<String, String> cols() {
        Map<String, String> c = cols;
        if (c != null) return c;
        c = new HashMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(
                    "select column_name as n from information_schema.columns where table_schema = database() and table_name = 'estate_requests'")) {
                String n = String.valueOf(r.get("n"));
                c.put(n.toLowerCase(Locale.ROOT), n);
            }
        } catch (RuntimeException ignored) {
            // leave empty
        }
        if (!c.isEmpty()) cols = c;
        return c;
    }

    public boolean tableExists() { return !cols().isEmpty(); }

    private String col(String[] cands) {
        Map<String, String> c = cols();
        for (String k : cands) if (c.containsKey(k)) return "`" + c.get(k) + "`";
        return null;
    }

    private static String key(String quoted) { return quoted == null ? null : quoted.replace("`", "").toLowerCase(Locale.ROOT); }

    // ------------------------------------------------------------------ helpers

    private static Object pick(Map<String, Object> row, String[] keys) {
        for (String k : keys) {
            Object v = row.get(k);
            if (v != null && !v.toString().trim().isEmpty()) return v;
        }
        return null;
    }

    private static Map<String, Object> lower(Map<String, Object> row) {
        Map<String, Object> m = new HashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) m.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        return m;
    }

    private Map<String, String> nameMap(String sql) {
        Map<String, String> m = new HashMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(sql)) {
                if (r.get("k") != null && r.get("v") != null) m.put(r.get("k").toString(), r.get("v").toString());
            }
        } catch (RuntimeException ignored) {
            // lookups are best effort
        }
        return m;
    }

    private static String num(Object o) {
        if (o == null || o.toString().trim().isEmpty()) return null;
        try {
            return new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US)).format(new BigDecimal(o.toString().trim()));
        } catch (RuntimeException e) {
            return o.toString();
        }
    }

    private static String range(Object a, Object b, Object single, String unit) {
        String x = num(a), y = num(b);
        if (x == null && y == null) { x = num(single); y = null; }
        if (x == null && y == null) return "—";
        if (x != null && y != null && !x.equals(y)) return x + " – " + y + unit;
        return (x != null ? x : y) + unit;
    }

    private static String purposeLabel(Object o) {
        if (o == null) return "—";
        String s = o.toString().toLowerCase(Locale.ROOT);
        if (s.contains("rent") || s.contains("ايجار") || s.contains("إيجار")) return "إيجار";
        if (s.contains("sale") || s.contains("sell") || s.contains("بيع") || s.contains("تمليك")) return "بيع";
        return o.toString();
    }

    private static boolean numeric(String s) { return s != null && s.matches("\\d+(\\.0+)?"); }

    // ------------------------------------------------------------------ list

    public Map<String, Object> filterOptions() {
        Map<String, Object> o = new LinkedHashMap<>();
        String pc = col(PURPOSE), st = col(STATUS), cat = col(CATEGORY), city = col(CITY);
        o.put("hasPurpose", pc != null);
        o.put("hasStatus", st != null);
        o.put("hasCategory", cat != null);
        o.put("hasCity", city != null);
        o.put("hasPrice", col(PRICE) != null || col(PMIN) != null || col(PMAX) != null);
        o.put("hasArea", col(AREA) != null || col(AMIN) != null || col(AMAX) != null);
        o.put("hasDate", col(CREATED) != null);
        if (pc != null) o.put("purposes", distinct(pc, null));
        if (st != null) o.put("statuses", distinct(st, null));
        if (cat != null) o.put("categories", jdbc.queryForList("select id, coalesce(name_ar, name) as label from categories order by label"));
        if (city != null) {
            Map<String, String> cityNames = nameMap("select city_id as k, name_ar as v from cities_lite");
            o.put("cities", distinct(city, cityNames));
        }
        return o;
    }

    private List<Map<String, String>> distinct(String column, Map<String, String> labels) {
        TreeMap<String, String> out = new TreeMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(
                    "select distinct " + column + " as v from estate_requests where " + column + " is not null limit 200")) {
                String v = String.valueOf(r.get("v"));
                if (v.trim().isEmpty()) continue;
                String label = labels != null && labels.containsKey(v) ? labels.get(v) : (labels == null ? purposeOrRaw(column, v) : v);
                out.put(v, label);
            }
        } catch (RuntimeException ignored) {
            // no options
        }
        List<Map<String, String>> list = new ArrayList<>();
        for (Map.Entry<String, String> e : out.entrySet()) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("value", e.getKey());
            m.put("label", e.getValue());
            list.add(m);
        }
        return list;
    }

    private String purposeOrRaw(String column, String v) {
        String k = key(column);
        for (String p : PURPOSE) if (p.equals(k)) return purposeLabel(v);
        return v;
    }

    public Map<String, Object> search(Map<String, String> f, int page, int size) {
        String user = col(USER);
        String from = " from estate_requests r" + (user == null ? "" : " left join users u on u.id = r." + user);
        StringBuilder w = new StringBuilder(" where 1=1");
        List<Object> a = new ArrayList<>();

        String q = f.get("q");
        if (q != null && !q.isBlank()) {
            List<String> parts = new ArrayList<>();
            String like = "%" + q.trim() + "%";
            for (String[] g : new String[][] {NAME, PHONE, NOTES}) {
                String c = col(g);
                if (c != null) { parts.add("r." + c + " like ?"); a.add(like); }
            }
            if (user != null) { parts.add("u.name like ?"); a.add(like); parts.add("u.phone like ?"); a.add(like); }
            if (!parts.isEmpty()) w.append(" and (").append(String.join(" or ", parts)).append(")");
        }
        eq(w, a, col(STATUS), f.get("status"));
        eq(w, a, col(PURPOSE), f.get("purpose"));
        eq(w, a, col(CATEGORY), f.get("category"));
        eq(w, a, col(CITY), f.get("city"));

        priceLike(w, a, col(PRICE), col(PMIN), col(PMAX), f.get("priceFrom"), f.get("priceTo"));
        priceLike(w, a, col(AREA), col(AMIN), col(AMAX), f.get("areaFrom"), f.get("areaTo"));

        String created = col(CREATED);
        if (created != null) {
            if (notBlank(f.get("dateFrom"))) { w.append(" and r.").append(created).append(" >= ?"); a.add(f.get("dateFrom") + " 00:00:00"); }
            if (notBlank(f.get("dateTo"))) { w.append(" and r.").append(created).append(" <= ?"); a.add(f.get("dateTo") + " 23:59:59"); }
        }

        String order = created == null ? "r.id" : "r." + created;
        String sort = f.get("sort");
        String dir = "old".equals(sort) ? "asc" : "desc";
        String matched = f.get("matched");
        boolean inMemory = "yes".equals(matched) || "no".equals(matched) || "matches".equals(sort);
        String select = "select r.*" + (user == null ? "" : ", u.name as _u_name, u.phone as _u_phone");

        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> cats = nameMap("select id as k, coalesce(name_ar, name) as v from categories");
        List<Map<String, Object>> rows = new ArrayList<>();
        long t;
        int pages, p;

        if (inMemory) {
            List<Map<String, Object>> all = jdbc.queryForList(
                    select + from + w + " order by " + order + " " + dir + ", r.id desc limit 1000", a.toArray());
            Map<String, int[]> counts = matches.countFor(all);
            List<Map<String, Object>> kept = new ArrayList<>();
            for (Map<String, Object> raw : all) {
                int[] c = counts.getOrDefault(String.valueOf(lower(raw).get("id")), new int[] {0, 0});
                boolean has = c[0] + c[1] > 0;
                if ("yes".equals(matched) && !has) continue;
                if ("no".equals(matched) && has) continue;
                Map<String, Object> d = decorate(lower(raw), cities, cats);
                putCounts(d, c);
                kept.add(d);
            }
            if ("matches".equals(sort)) {
                kept.sort((x, y) -> {
                    int cx = (Integer) x.get("mExact") * 1000 + (Integer) x.get("mSimilar");
                    int cy = (Integer) y.get("mExact") * 1000 + (Integer) y.get("mSimilar");
                    return Integer.compare(cy, cx);
                });
            }
            t = kept.size();
            pages = (int) Math.max(1, (t + size - 1) / size);
            p = Math.min(Math.max(0, page), pages - 1);
            rows = new ArrayList<>(kept.subList(p * size, (int) Math.min(t, (long) (p + 1) * size)));
        } else {
            Long total = jdbc.queryForObject("select count(*)" + from + w, Long.class, a.toArray());
            t = total == null ? 0 : total;
            pages = (int) Math.max(1, (t + size - 1) / size);
            p = Math.min(Math.max(0, page), pages - 1);
            List<Object> pa = new ArrayList<>(a);
            pa.add(size);
            pa.add(p * size);
            List<Map<String, Object>> raw = jdbc.queryForList(
                    select + from + w + " order by " + order + " " + dir + ", r.id desc limit ? offset ?", pa.toArray());
            Map<String, int[]> counts;
            try {
                counts = matches.countFor(raw);
            } catch (RuntimeException e) {
                counts = new HashMap<>();
            }
            for (Map<String, Object> r : raw) {
                Map<String, Object> d = decorate(lower(r), cities, cats);
                putCounts(d, counts.getOrDefault(String.valueOf(lower(r).get("id")), new int[] {0, 0}));
                rows.add(d);
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rows", rows);
        res.put("total", t);
        res.put("page", p);
        res.put("pages", pages);
        res.put("first", p == 0);
        res.put("last", p >= pages - 1);
        return res;
    }

    private static void putCounts(Map<String, Object> d, int[] c) {
        d.put("mExact", c[0]);
        d.put("mSimilar", c[1]);
        d.put("mTotal", c[0] + c[1]);
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }

    private static void eq(StringBuilder w, List<Object> a, String column, String value) {
        if (column != null && notBlank(value)) { w.append(" and r.").append(column).append(" = ?"); a.add(value); }
    }

    /** Overlap filter that works for single-value columns and for from/to columns. */
    private static void priceLike(StringBuilder w, List<Object> a, String single, String min, String max, String from, String to) {
        boolean hasFrom = notBlank(from), hasTo = notBlank(to);
        if (!hasFrom && !hasTo) return;
        try {
            if (hasFrom) new BigDecimal(from.trim());
            if (hasTo) new BigDecimal(to.trim());
        } catch (NumberFormatException e) {
            return;
        }
        if (min != null || max != null) {
            String lo = min != null ? "r." + min : "r." + max, hi = max != null ? "r." + max : "r." + min;
            if (hasFrom) { w.append(" and (").append(hi).append(" is null or ").append(hi).append(" >= ?)"); a.add(new BigDecimal(from.trim())); }
            if (hasTo) { w.append(" and (").append(lo).append(" is null or ").append(lo).append(" <= ?)"); a.add(new BigDecimal(to.trim())); }
        } else if (single != null) {
            if (hasFrom) { w.append(" and r.").append(single).append(" >= ?"); a.add(new BigDecimal(from.trim())); }
            if (hasTo) { w.append(" and r.").append(single).append(" <= ?"); a.add(new BigDecimal(to.trim())); }
        }
    }

    private Map<String, Object> decorate(Map<String, Object> r, Map<String, String> cities, Map<String, String> cats) {
        Map<String, Object> o = new LinkedHashMap<>();
        Object name = pick(r, NAME);
        if (name == null) name = r.get("_u_name");
        Object phone = pick(r, PHONE);
        if (phone == null) phone = r.get("_u_phone");
        Object cityRaw = pick(r, CITY);
        String city = cityRaw == null ? "—" : (numeric(cityRaw.toString()) ? cities.getOrDefault(cityRaw.toString().replaceAll("\\.0+$", ""), cityRaw.toString()) : cityRaw.toString());
        Object cat = pick(r, CATEGORY);
        Object status = pick(r, STATUS);
        Object created = pick(r, CREATED);
        o.put("id", r.get("id"));
        o.put("name", name == null ? "—" : name.toString());
        o.put("phone", phone == null ? null : phone.toString());
        o.put("wa", Phones.wa(phone == null ? null : phone.toString()));
        o.put("tel", Phones.tel(phone == null ? null : phone.toString()));
        o.put("purpose", purposeLabel(pick(r, PURPOSE)));
        o.put("category", cat == null ? "—" : cats.getOrDefault(cat.toString().replaceAll("\\.0+$", ""), cat.toString()));
        o.put("city", city);
        o.put("price", range(pick(r, PMIN), pick(r, PMAX), pick(r, PRICE), " ريال"));
        o.put("area", range(pick(r, AMIN), pick(r, AMAX), pick(r, AREA), " م²"));
        o.put("status", status == null ? "—" : status.toString());
        o.put("created", created == null ? "—" : created.toString().substring(0, Math.min(10, created.toString().length())));
        Object notes = pick(r, NOTES);
        o.put("notes", notes == null ? null : notes.toString());
        return o;
    }

    public Map<String, Object> counters() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", 0L); m.put("today", 0L); m.put("week", 0L); m.put("sale", 0L); m.put("rent", 0L);
        try {
            m.put("total", scalar("select count(*) from estate_requests"));
            String c = col(CREATED);
            if (c != null) {
                m.put("today", scalar("select count(*) from estate_requests where date(" + c + ") = ?", java.sql.Date.valueOf(LocalDate.now(RIYADH))));
                m.put("week", scalar("select count(*) from estate_requests where " + c + " >= date_sub(now(), interval 7 day)"));
            }
            String p = col(PURPOSE);
            if (p != null) {
                m.put("sale", scalar("select count(*) from estate_requests where " + p + " like '%sale%' or " + p + " like '%بيع%'"));
                m.put("rent", scalar("select count(*) from estate_requests where " + p + " like '%rent%' or " + p + " like '%ايجار%' or " + p + " like '%إيجار%'"));
            }
        } catch (RuntimeException ignored) {
            // keep zeros
        }
        return m;
    }

    private long scalar(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ details

    public Map<String, Object> detail(long id) {
        String user = col(USER);
        List<Map<String, Object>> raw = jdbc.queryForList(
                "select r.*" + (user == null ? "" : ", u.name as _u_name, u.phone as _u_phone, u.email as _u_email")
              + " from estate_requests r" + (user == null ? "" : " left join users u on u.id = r." + user) + " where r.id = ?", id);
        if (raw.isEmpty()) return null;
        Map<String, Object> r = lower(raw.get(0));
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> cats = nameMap("select id as k, coalesce(name_ar, name) as v from categories");
        Map<String, Object> d = decorate(r, cities, cats);

        String requester = String.valueOf(d.get("name"));
        String msg = "مرحبًا " + requester + "، نتواصل معك من تطبيق أبعاد بخصوص طلبك رقم " + id
                + (d.get("category").equals("—") ? "" : " (" + d.get("category") + ")")
                + (d.get("city").equals("—") ? "" : " في " + d.get("city"))
                + ". وجدنا لك خيارات مناسبة، متى يناسبك التواصل؟";
        d.put("waLink", Phones.waLink((String) d.get("phone"), msg));
        d.put("email", r.get("_u_email"));
        d.put("userId", pick(r, USER));

        List<Map<String, String>> all = new ArrayList<>();
        for (Map.Entry<String, Object> e : new TreeMap<>(r).entrySet()) {
            if (e.getKey().startsWith("_u_") || e.getValue() == null || e.getValue().toString().trim().isEmpty()) continue;
            if (e.getKey().matches(".*(pass|token|secret|otp|fcm|remember).*")) continue;
            Map<String, String> kv = new LinkedHashMap<>();
            kv.put("l", e.getKey());
            String v = e.getValue().toString();
            kv.put("v", v.length() > 300 ? v.substring(0, 300) + "…" : v);
            all.add(kv);
        }
        d.put("all", all);

        List<Map<String, Object>> suitable;
        try {
            suitable = matches.suitableFor(raw.get(0), 8);
        } catch (RuntimeException e) {
            suitable = new ArrayList<>();
        }
        for (Map<String, Object> s : suitable) {
            String text = "مرحبًا، نتواصل معك من تطبيق أبعاد بخصوص عقارك رقم " + s.get("id")
                    + " لوجود عميل مهتم بمواصفات مشابهة. هل ما زال متاحًا؟";
            s.put("waLink", Phones.waLink((String) s.get("contactPhone"), text));
        }
        d.put("suitable", suitable);
        int ex = 0;
        for (Map<String, Object> x : suitable) if ("exact".equals(x.get("grade"))) ex++;
        d.put("mExact", ex);
        d.put("mSimilar", suitable.size() - ex);
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            info = matches.specInfo(raw.get(0));
        } catch (RuntimeException ignored) {
            info.put("ok", true);
        }
        d.put("info", info);
        return d;
    }
}
