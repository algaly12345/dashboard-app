package com.realestate.admin.service;

import com.realestate.admin.service.VaultMatcher.Config;
import com.realestate.admin.service.VaultMatcher.Result;
import com.realestate.admin.service.VaultMatcher.Spec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Finds the counterparty for every open vault item and stores the pairs in vault_matches.
 * Estates and estate_requests are read with select *, and each field is picked from a list of
 * candidate column names, so the diagnostics page shows what was detected.
 */
@Service
public class VaultMatchService {

    private static final Logger log = LoggerFactory.getLogger(VaultMatchService.class);
    public static final Map<String, String> MSTATUS = new LinkedHashMap<>();
    static {
        MSTATUS.put("new", "جديدة");
        MSTATUS.put("contacted", "تم التواصل");
        MSTATUS.put("done", "منتهية");
        MSTATUS.put("dismissed", "مستبعدة");
    }

    /** يختار أعمدة العقارات مع قصّ النصوص الطويلة وتجاهل الـ blob، لتفادي امتلاء الذاكرة. */
    private volatile String estateCols;
    private String estateSelect() {
        String cols = estateCols;
        if (cols == null) {
            try {
                StringBuilder sb = new StringBuilder();
                for (Map<String, Object> c : jdbc.queryForList(
                        "select column_name as c, data_type as t from information_schema.columns "
                        + "where table_schema = database() and table_name = 'estates' order by ordinal_position")) {
                    String name = String.valueOf(c.get("c")).replace("`", "");
                    String t = String.valueOf(c.get("t")).toLowerCase();
                    if (t.contains("blob") || t.contains("binary")) continue;
                    if (sb.length() > 0) sb.append(", ");
                    if (t.equals("text") || t.equals("mediumtext") || t.equals("longtext") || t.equals("json")) {
                        sb.append("left(`").append(name).append("`, 1500) as `").append(name).append("`");
                    } else {
                        sb.append("`").append(name).append("`");
                    }
                }
                cols = sb.length() == 0 ? "*" : sb.toString();
            } catch (Exception e) {
                cols = "*";
            }
            estateCols = cols;
        }
        return "select " + cols + " from estates";
    }

    private static final String[] C_PURPOSE = {"advertisement_type", "advertisementtype", "purpose", "request_type", "type"};
    private static final String[] C_CATEGORY = {"category_id", "categoryid"};
    private static final String[] C_CITY = {"city_id", "city", "city_name"};
    private static final String[] C_DISTRICT = {"districts", "district", "district_id", "district_ids", "district_name"};
    private static final String[] C_ROOMS = {"numberofrooms", "number_of_rooms", "rooms", "bedrooms", "bedroom", "room_count", "rooms_count"};
    private static final String[] C_AREA = {"area", "space", "size", "land_area"};
    private static final String[] C_AREA_MIN = {"area_min", "area_from", "min_area", "space_from", "from_area"};
    private static final String[] C_AREA_MAX = {"area_max", "area_to", "max_area", "space_to", "to_area"};
    private static final String[] C_PRICE = {"price", "total_price", "totalprice"};
    private static final String[] C_PRICE_MIN = {"price_min", "price_from", "min_price", "from_price", "budget_min"};
    private static final String[] C_PRICE_MAX = {"price_max", "price_to", "max_price", "to_price", "budget_max"};
    private static final String[] C_USAGE = {"usage_type", "usage", "property_usage", "use_type"};
    private static final String[] C_USER = {"user_id", "userid"};

    private final JdbcTemplate jdbc;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String lastRun = "لم يعمل بعد";

    private final VaultService vault;

    public VaultMatchService(JdbcTemplate jdbc, VaultService vault) {
        this.jdbc = jdbc;
        this.vault = vault;
    }

    public String lastRun() { return lastRun; }

    public boolean tableExists() {
        try {
            Long n = jdbc.queryForObject("select count(*) from information_schema.tables"
                    + " where table_schema = database() and table_name = 'vault_matches'", Long.class);
            return n != null && n > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ row helpers

    private static Map<String, Object> lower(Map<String, Object> row) {
        Map<String, Object> m = new HashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) m.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        return m;
    }

    private static Object pick(Map<String, Object> row, String[] keys) {
        for (String k : keys) {
            Object v = row.get(k);
            if (v != null && !v.toString().trim().isEmpty()) return v;
        }
        return null;
    }

    private static String pickKey(Map<String, Object> row, String[] keys) {
        for (String k : keys) if (row.containsKey(k)) return k;
        return null;
    }

    private static Double dbl(Object o) {
        if (o == null) return null;
        if (o instanceof Boolean) return ((Boolean) o) ? 1.0 : 0.0;
        try {
            return new BigDecimal(o.toString().replace(",", "").trim()).doubleValue();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Long lng(Object o) {
        Double d = dbl(o);
        return d == null ? null : d.longValue();
    }

    private static String purpose(Object o) {
        if (o == null) return null;
        String s = o.toString().toLowerCase(Locale.ROOT);
        if (s.contains("rent") || s.contains("ايجار") || s.contains("إيجار")) return "rent";
        if (s.contains("sale") || s.contains("sell") || s.contains("بيع") || s.contains("تمليك")) return "sale";
        return null;
    }

    private static String usage(Object o) {
        if (o == null) return null;
        String s = o.toString().toLowerCase(Locale.ROOT);
        if (s.contains("mixed") || s.contains("مختلط")) return "mixed";
        boolean res = s.contains("resid") || s.contains("سكن") || s.contains("سكني");
        boolean com = s.contains("commer") || s.contains("تجار");
        if (res && com) return "mixed";
        if (res) return "res";
        if (com) return "com";
        return null;
    }

    /** Close categories share a group: villa/duplex and apartment/floor (by Arabic name). */
    private static Map<Long, String> categoryGroups(Map<Long, String> names) {
        Map<Long, String> g = new HashMap<>();
        for (Map.Entry<Long, String> e : names.entrySet()) {
            String n = VaultMatcher.norm(e.getValue());
            if (n == null) continue;
            if (n.contains("فيلا") || n.contains("دوبلكس")) g.put(e.getKey(), "villa");
            else if (n.contains("شقه") || n.equals("دور") || n.contains("دور ")) g.put(e.getKey(), "apt");
        }
        return g;
    }

    private static boolean numeric(String s) {
        return s != null && s.matches("\\d+(\\.0+)?");
    }

    private String cityOf(Object o, Map<String, String> cities) {
        if (o == null) return null;
        String s = o.toString().trim();
        if (numeric(s)) {
            String key = s.contains(".") ? s.substring(0, s.indexOf('.')) : s;
            return VaultMatcher.norm(cities.get(key));
        }
        return textCity(s, cities);
    }

    private Map<String, String> knownFor;
    private java.util.Set<String> known;

    /** Free-text city such as "القويعية - الرويضة" or "مدينه الجبيل الصناعيه": pick the part that is a known city. */
    private String textCity(String s, Map<String, String> cities) {
        if (known == null || knownFor != cities) {
            java.util.Set<String> k = new java.util.HashSet<>();
            for (String v : cities.values()) { String n = VaultMatcher.norm(v); if (n != null) k.add(n); }
            known = k; knownFor = cities;
        }
        String whole = tidyCity(VaultMatcher.norm(s));
        if (whole == null || known.contains(whole)) return whole;
        String first = null;
        for (String part : s.split("\\s+-\\s+|\\s*[-–/،,]\\s*")) {
            String n = tidyCity(VaultMatcher.norm(part));
            if (n == null) continue;
            if (first == null) first = n;
            if (known.contains(n)) return n;
        }
        return first != null ? first : whole;
    }

    private static String tidyCity(String n) {
        if (n == null) return null;
        n = n.replaceAll("^(اماره منطقه|امارة منطقة)\\s+", "").replaceAll("\\s+الصناعيه$", "").trim();
        return n.isEmpty() ? null : n;
    }

    private void addDistricts(Spec spec, Object o, Map<String, String> districts) {
        if (o == null) return;
        for (String tok : o.toString().split("[,،;|\\[\\]\"]+")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            String n = numeric(t) ? VaultMatcher.norm(districts.get(t.contains(".") ? t.substring(0, t.indexOf('.')) : t))
                                  : VaultMatcher.norm(t);
            if (n != null) spec.districts.add(n);
        }
    }

    private Map<String, String> nameMap(String sql) {
        Map<String, String> m = new HashMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(sql)) {
                if (r.get("k") != null && r.get("v") != null) m.put(r.get("k").toString(), r.get("v").toString());
            }
        } catch (RuntimeException e) {
            log.warn("vault match lookup failed: {}", e.getMessage());
        }
        return m;
    }

    // ------------------------------------------------------------------ candidates

    private static final class Cand {
        String type;        // estate | estate_request | vault_item
        long id;
        Spec spec;
        String summary;
        Long contactUserId;
        String contactName, contactPhone;
    }

    private static final java.util.regex.Pattern ROOMS_A = java.util.regex.Pattern.compile("(\\d{1,2})\\s*(?:غرف|غرفة)\\s*(?:نوم|ماستر)");
    private static final java.util.regex.Pattern ROOMS_B = java.util.regex.Pattern.compile("(?:عدد\\s*)?غرف\\s*(?:ال)?نوم\\s*[:：\\-]?\\s*(\\d{1,2})");

    /** Bedrooms written in free text, e.g. "٣ غرف نوم" or "عدد غرف النوم: 6". Null when not found. */
    static Integer roomsFromText(String t) {
        if (t == null) return null;
        StringBuilder b = new StringBuilder();
        for (char ch : t.toCharArray()) {
            if (ch >= '\u0660' && ch <= '\u0669') b.append((char) ('0' + (ch - '\u0660')));
            else if (ch >= '\u06F0' && ch <= '\u06F9') b.append((char) ('0' + (ch - '\u06F0')));
            else b.append(ch);
        }
        String n = b.toString();
        java.util.regex.Matcher m = ROOMS_A.matcher(n);
        if (!m.find()) { m = ROOMS_B.matcher(n); if (!m.find()) return null; }
        try {
            int v = Integer.parseInt(m.group(1));
            return v > 0 && v <= 30 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String summarize(Spec s, Map<Long, String> categoryNames, Map<String, String> cityDisplay, Object rawCity) {
        List<String> parts = new ArrayList<>();
        if (s.categoryId != null && categoryNames.get(s.categoryId) != null) parts.add(categoryNames.get(s.categoryId));
        if (s.purpose != null) parts.add("sale".equals(s.purpose) ? "بيع" : "إيجار");
        if (rawCity != null) parts.add(rawCity.toString());
        if (!s.districts.isEmpty()) parts.add("حي " + String.join("، ", s.districts));
        String area = rng(s.areaMin, s.areaMax, " م²");
        if (area != null) parts.add(area);
        String price = rng(s.priceMin, s.priceMax, " ريال");
        if (price != null) parts.add(price);
        if (s.rooms != null) parts.add(s.rooms + " غرف نوم");
        return String.join(" · ", parts);
    }

    private static String rng(Double a, Double b, String unit) {
        DecimalFormat f = new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US));
        boolean ha = a != null && a > 0, hb = b != null && b > 0;
        if (!ha && !hb) return null;
        if (ha && hb && !a.equals(b)) return f.format(a) + "–" + f.format(b) + unit;
        return f.format(ha ? a : b) + unit;
    }

    private Spec specFrom(Map<String, Object> r, Map<String, String> cities, Map<String, String> districts, Map<Long, String> groups) {
        Spec s = new Spec();
        s.purpose = purpose(pick(r, C_PURPOSE));
        s.categoryId = lng(pick(r, C_CATEGORY));
        s.city = cityOf(pick(r, C_CITY), cities);
        addDistricts(s, pick(r, C_DISTRICT), districts);
        s.userId = lng(pick(r, C_USER));
        s.usage = usage(pick(r, C_USAGE));
        s.categoryGroup = s.categoryId == null ? null : groups.get(s.categoryId);
        Double a = dbl(pick(r, C_AREA)), p = dbl(pick(r, C_PRICE));
        s.areaMin = dbl(pick(r, C_AREA_MIN));
        s.areaMax = dbl(pick(r, C_AREA_MAX));
        s.priceMin = dbl(pick(r, C_PRICE_MIN));
        s.priceMax = dbl(pick(r, C_PRICE_MAX));
        Double rm = dbl(pick(r, C_ROOMS));
        s.rooms = rm == null || rm <= 0 ? null : (int) Math.round(rm);
        if (s.areaMin == null && s.areaMax == null) { s.areaMin = a; s.areaMax = a; }
        if (s.priceMin == null && s.priceMax == null) { s.priceMin = p; s.priceMax = p; }
        return s;
    }

    // ------------------------------------------------------------------ request districts (pivot table)

    /** Districts of app requests live in the pivot table estate_request_district. Returns request id to normalized names. */
    private Map<String, java.util.Set<String>> requestDistricts(Map<String, String> districts) {
        Map<String, java.util.Set<String>> out = new HashMap<>();
        try {
            String reqCol = null, distCol = null;
            for (Map<String, Object> c : jdbc.queryForList(
                    "select column_name as n from information_schema.columns where table_schema = database()"
                  + " and table_name = 'estate_request_district'")) {
                String n = String.valueOf(c.get("n"));
                String l = n.toLowerCase(Locale.ROOT);
                if (l.contains("request") && reqCol == null) reqCol = n;
                else if (l.contains("district") && distCol == null) distCol = n;
            }
            if (reqCol == null || distCol == null) return out;
            for (Map<String, Object> r : jdbc.queryForList(
                    "select `" + reqCol + "` as rid, `" + distCol + "` as did from estate_request_district")) {
                if (r.get("rid") == null || r.get("did") == null) continue;
                String name = VaultMatcher.norm(districts.get(String.valueOf(r.get("did")).replaceAll("\\.0+$", "")));
                if (name != null) out.computeIfAbsent(String.valueOf(r.get("rid")), k -> new java.util.HashSet<>()).add(name);
            }
        } catch (RuntimeException ignored) {
            // pivot table missing: requests simply have no district
        }
        return out;
    }

    private static void mergeDistricts(Spec s, Map<String, Object> row, Map<String, java.util.Set<String>> byRequest) {
        Object id = row.get("id");
        if (id == null) return;
        java.util.Set<String> d = byRequest.get(String.valueOf(id));
        if (d != null) s.districts.addAll(d);
    }

    // ------------------------------------------------------------------ run

    /** Returns a short report text. Safe to call from the scheduler and from the admin button. */
    public String runCycle() {
        if (!running.compareAndSet(false, true)) return "دورة المطابقة تعمل حاليًا";
        long t0 = System.currentTimeMillis();
        try {
            if (!tableExists()) return "جدول vault_matches غير موجود";
            Timestamp cycleStart = jdbc.queryForObject("select now()", Timestamp.class);

            Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
            Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
            Map<Long, String> categoryNames = new HashMap<>();
            for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
                categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
            }
            Map<Long, String> groups = categoryGroups(categoryNames);
            Config cfg = loadConfig();
            Map<String, String> userNames = nameMap("select id as k, name as v from users");
            Map<String, String> userPhones = nameMap("select id as k, phone as v from users");

            // vault items (open only)
            List<Map<String, Object>> vrows = jdbc.queryForList(
                    "select * from vault_items where status in ('new','active','negotiating')");
            List<Cand> vaultCands = new ArrayList<>();
            Map<Long, Spec> vaultSpec = new HashMap<>();
            Map<Long, String> vaultKind = new HashMap<>();
            for (Map<String, Object> raw : vrows) {
                Map<String, Object> r = lower(raw);
                Spec s = new Spec();
                s.purpose = purpose(r.get("purpose"));
                s.categoryId = lng(r.get("category_id"));
                s.city = cityOf(r.get("city_id"), cities);
                addDistricts(s, r.get("district_ids"), districts);
                s.areaMin = dbl(r.get("area_min")); s.areaMax = dbl(r.get("area_max"));
                s.priceMin = dbl(r.get("price_min")); s.priceMax = dbl(r.get("price_max"));
                s.userId = lng(r.get("user_id"));
                s.usage = usage(r.get("usage_type"));
                s.categoryGroup = s.categoryId == null ? null : groups.get(s.categoryId);
                long id = lng(r.get("id"));
                vaultSpec.put(id, s);
                vaultKind.put(id, String.valueOf(r.get("kind")));
                Cand c = new Cand();
                c.type = "vault_item"; c.id = id; c.spec = s;
                c.contactUserId = s.userId;
                c.contactName = s.userId == null ? null : userNames.get(String.valueOf(s.userId));
                c.contactPhone = s.userId == null ? null : userPhones.get(String.valueOf(s.userId));
                c.summary = summarize(s, categoryNames, cities, cityRaw(r.get("city_id"), cities));
                vaultCands.add(c);
            }

            // estates and estate requests
            List<Cand> estates = new ArrayList<>();
            for (Map<String, Object> raw : jdbc.queryForList(estateSelect())) {
                Map<String, Object> r = lower(raw);
                Cand c = new Cand();
                c.type = "estate"; c.id = lng(r.get("id")) == null ? 0 : lng(r.get("id"));
                c.spec = specFrom(r, cities, districts, groups);
                c.contactUserId = c.spec.userId;
                Object adv = r.get("advertisername");
                if (adv == null) adv = r.get("advertiser_name");
                c.contactName = adv != null ? adv.toString()
                        : (c.spec.userId == null ? null : userNames.get(String.valueOf(c.spec.userId)));
                c.contactPhone = c.spec.userId == null ? null : userPhones.get(String.valueOf(c.spec.userId));
                c.summary = summarize(c.spec, categoryNames, cities, pick(r, C_CITY) == null ? null : cityRaw(pick(r, C_CITY), cities));
                estates.add(c);
            }
            List<Cand> requests = new ArrayList<>();
            Map<String, java.util.Set<String>> reqDistricts = requestDistricts(districts);
            for (Map<String, Object> raw : jdbc.queryForList("select * from estate_requests")) {
                Map<String, Object> r = lower(raw);
                Cand c = new Cand();
                c.type = "estate_request"; c.id = lng(r.get("id")) == null ? 0 : lng(r.get("id"));
                c.spec = specFrom(r, cities, districts, groups);
                mergeDistricts(c.spec, r, reqDistricts);
                c.contactUserId = c.spec.userId;
                c.contactName = c.spec.userId == null ? null : userNames.get(String.valueOf(c.spec.userId));
                c.contactPhone = c.spec.userId == null ? null : userPhones.get(String.valueOf(c.spec.userId));
                c.summary = summarize(c.spec, categoryNames, cities, pick(r, C_CITY) == null ? null : cityRaw(pick(r, C_CITY), cities));
                requests.add(c);
            }

            List<Cand> waOfferC = new ArrayList<>(), waRequestC = new ArrayList<>();
            try {
                WaCtx wc = waContext();
                for (Src w : wc.waOffers) waOfferC.add(waCand(w, wc));
                for (Src w : wc.waRequests) waRequestC.add(waCand(w, wc));
            } catch (RuntimeException ex) {
                log.warn("wa records skipped in cycle: {}", ex.getMessage());
            }
            int saved = 0;
            for (Cand v : vaultCands) {
                boolean isRequest = "request".equals(vaultKind.get(v.id));
                List<Cand> pool = new ArrayList<>();
                if (isRequest) {
                    pool.addAll(estates);
                    pool.addAll(waOfferC);
                    for (Cand o : vaultCands) if ("offer".equals(vaultKind.get(o.id))) pool.add(o);
                } else {
                    pool.addAll(requests);
                    pool.addAll(waRequestC);
                    for (Cand o : vaultCands) if ("request".equals(vaultKind.get(o.id))) pool.add(o);
                }
                for (Cand c : pool) {
                    Result res = isRequest ? VaultMatcher.score(c.spec, v.spec, cfg) : VaultMatcher.score(v.spec, c.spec, cfg);
                    if (res == null) continue;
                    jdbc.update("insert into vault_matches (vault_item_id, counterpart_type, counterpart_id, score, reasons,"
                            + " summary, contact_user_id, contact_name, contact_phone, status, stale, created_at, updated_at)"
                            + " values (?,?,?,?,?,?,?,?,?, 'new', 0, now(), now())"
                            + " on duplicate key update score = values(score), reasons = values(reasons),"
                            + " summary = values(summary), contact_user_id = values(contact_user_id),"
                            + " contact_name = values(contact_name), contact_phone = values(contact_phone),"
                            + " stale = 0, updated_at = now()",
                            v.id, c.type, c.id, res.score, String.join("، ", res.reasons),
                            cut(c.summary, 480), c.contactUserId, cut(c.contactName, 190), cut(c.contactPhone, 60));
                    saved++;
                }
            }
            int stale = jdbc.update("update vault_matches set stale = 1 where updated_at < ? and stale = 0", cycleStart);
            lastRun = new Timestamp(System.currentTimeMillis()).toString().substring(0, 19);
            String msg = "عناصر: " + vaultCands.size() + " · مطابقات: " + saved + " · أُغلقت: " + stale
                    + " · " + (System.currentTimeMillis() - t0) + "ms";
            log.info("vault match cycle: {}", msg);
            return msg;
        } catch (RuntimeException e) {
            log.error("vault match cycle failed", e);
            return "فشلت الدورة: " + e.getMessage();
        } finally {
            running.set(false);
        }
    }

    private Cand waCand(Src w, WaCtx c) {
        Cand x = new Cand();
        x.type = w.type; x.id = w.id; x.spec = w.spec;
        x.contactName = cut(str(w.row.get("contact_name")), 190);
        x.contactPhone = cut(str(w.row.get("contact_phone")), 60);
        x.summary = summarize(w.spec, c.categoryNames, c.cities, str(w.row.get("city_name")));
        return x;
    }

    private static String cpLabelOf(String ct) {
        if ("estate".equals(ct)) return "عقار منشور";
        if ("estate_request".equals(ct)) return "طلب في التطبيق";
        if ("wa_offer".equals(ct)) return "واتساب · عرض";
        if ("wa_request".equals(ct)) return "واتساب · طلب";
        return "ذاكرة عقار";
    }

    private Object cityRaw(Object o, Map<String, String> cities) {
        if (o == null) return null;
        String s = o.toString().trim();
        if (numeric(s)) return cities.get(s.contains(".") ? s.substring(0, s.indexOf('.')) : s);
        return s;
    }

    private static String cut(String s, int n) {
        if (s == null) return null;
        return s.length() <= n ? s : s.substring(0, n);
    }

    // ------------------------------------------------------------------ inbox

    public Map<String, Object> inbox(String status, String kind, String grade, String q, int page, int size) {
        Config cfg = loadConfig();
        StringBuilder w = new StringBuilder(" where m.stale = 0");
        List<Object> args = new ArrayList<>();
        if (status != null && MSTATUS.containsKey(status)) { w.append(" and m.status = ?"); args.add(status); }
        else if (status == null || status.isEmpty()) { w.append(" and m.status <> 'dismissed'"); }
        if ("offer".equals(kind) || "request".equals(kind)) { w.append(" and v.kind = ?"); args.add(kind); }
        if ("exact".equals(grade)) { w.append(" and m.score >= ?"); args.add(cfg.exactMin); }
        else if ("similar".equals(grade)) { w.append(" and m.score >= ? and m.score < ?"); args.add(cfg.similarMin); args.add(cfg.exactMin); }
        if (q != null && !q.trim().isEmpty()) {
            String like = "%" + q.trim() + "%";
            w.append(" and (v.client_name like ? or v.client_phone like ? or m.summary like ? or m.contact_name like ? or m.contact_phone like ? or u.name like ?)");
            for (int i = 0; i < 6; i++) args.add(like);
        }
        String from = " from vault_matches m join vault_items v on v.id = m.vault_item_id left join users u on u.id = v.user_id";
        Long total = jdbc.queryForObject("select count(*)" + from + w, Long.class, args.toArray());
        long t = total == null ? 0 : total;
        int pages = (int) Math.max(1, (t + size - 1) / size);
        int p = Math.min(Math.max(0, page), pages - 1);
        List<Object> pa = new ArrayList<>(args);
        pa.add(size); pa.add(p * size);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select m.id, m.score, m.reasons, m.summary, m.counterpart_type, m.counterpart_id, m.status, m.contact_user_id,"
              + " m.contact_name, m.contact_phone, m.created_at, v.id as item_id, v.kind, v.client_name, v.client_phone,"
              + " v.purpose, u.name as broker_name, u.phone as broker_phone"
              + from + w + " order by m.score desc, m.id desc limit ? offset ?", pa.toArray());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> o = new LinkedHashMap<>(r);
            String ct = String.valueOf(r.get("counterpart_type"));
            Number sc = (Number) r.get("score");
            o.put("grade", sc != null && sc.intValue() >= cfg.exactMin ? "exact" : "similar");
            o.put("gradeLabel", sc != null && sc.intValue() >= cfg.exactMin ? "مطابق" : "شبيه");
            Map<String, Object> det = vault.details(((Number) r.get("item_id")).longValue());
            o.put("item", det);
            o.put("cpLabel", cpLabelOf(ct));
            o.put("statusLabel", MSTATUS.getOrDefault(String.valueOf(r.get("status")), String.valueOf(r.get("status"))));
            Object ph = r.get("client_phone");
            o.put("clientWa", Phones.wa(ph == null ? null : ph.toString()));
            Object cph = r.get("contact_phone");
            o.put("contactWa", Phones.wa(cph == null ? null : cph.toString()));
            out.add(o);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rows", out);
        res.put("total", t);
        res.put("page", p);
        res.put("pages", pages);
        res.put("first", p == 0);
        res.put("last", p >= pages - 1);
        return res;
    }

    public Map<String, Long> counts() {
        Map<String, Long> m = new LinkedHashMap<>();
        for (String k : MSTATUS.keySet()) m.put(k, 0L);
        for (Map<String, Object> r : jdbc.queryForList(
                "select status, count(*) as n from vault_matches where stale = 0 group by status")) {
            m.put(String.valueOf(r.get("status")), ((Number) r.get("n")).longValue());
        }
        return m;
    }

    public boolean setStatus(long id, String status) {
        if (!MSTATUS.containsKey(status)) return false;
        return jdbc.update("update vault_matches set status = ?, updated_at = updated_at where id = ?", status, id) > 0;
    }

    /** Number of live matches (exact, similar) per vault item id. */
    public Map<Long, int[]> countsForItems(java.util.Collection<Long> ids) {
        Map<Long, int[]> out = new HashMap<>();
        if (ids == null || ids.isEmpty() || !tableExists()) return out;
        Config cfg = loadConfig();
        StringBuilder ph = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (Long id : ids) { ph.append(ph.length() == 0 ? "?" : ",?"); args.add(id); }
        for (Map<String, Object> r : jdbc.queryForList(
                "select vault_item_id as id, score from vault_matches where stale = 0 and status <> 'dismissed'"
              + " and vault_item_id in (" + ph + ")", args.toArray())) {
            Long id = lng(r.get("id"));
            if (id == null) continue;
            int sc = ((Number) r.get("score")).intValue();
            int[] c = out.computeIfAbsent(id, k -> new int[2]);
            c[sc >= cfg.exactMin ? 0 : 1]++;
        }
        return out;
    }

    public List<Map<String, Object>> forItem(long itemId) {
        Config cfg = loadConfig();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select id, score, reasons, summary, counterpart_type, counterpart_id, status, contact_name, contact_phone"
              + " from vault_matches where vault_item_id = ? and stale = 0 and status <> 'dismissed' order by score desc limit 20", itemId)) {
            Map<String, Object> o = new LinkedHashMap<>(r);
            int sc = ((Number) r.get("score")).intValue();
            o.put("grade", sc >= cfg.exactMin ? "exact" : "similar");
            o.put("gradeLabel", sc >= cfg.exactMin ? "مطابق" : "شبيه");
            String ct = String.valueOf(r.get("counterpart_type"));
            o.put("cpLabel", cpLabelOf(ct));
            out.add(o);
        }
        return out;
    }

    // ------------------------------------------------------------------ match details

    private static String usageLabel(String u) {
        if (u == null) return "—";
        return "res".equals(u) ? "سكني" : ("com".equals(u) ? "تجاري" : "سكني تجاري");
    }

    private static Map<String, String> kv(String l, String v) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("l", l);
        m.put("v", v == null || v.trim().isEmpty() ? "—" : v);
        return m;
    }

    private String districtDisplay(Object raw, Map<String, String> districts) {
        if (raw == null) return "—";
        List<String> out = new ArrayList<>();
        for (String tok : raw.toString().split("[,،;|\\[\\]\"]+")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            if (numeric(t)) {
                String n = districts.get(t.contains(".") ? t.substring(0, t.indexOf('.')) : t);
                out.add(n == null ? t : n);
            } else out.add(t);
        }
        return out.isEmpty() ? "—" : String.join("، ", out);
    }

    private Map<String, Object> sideFromVault(Map<String, Object> d) {
        Map<String, Object> side = new LinkedHashMap<>();
        side.put("title", d.get("kindLabel") + " #" + d.get("id"));
        side.put("source", "ذاكرة العقار");
        side.put("badge", d.get("statusLabel"));
        side.put("kind", d.get("kind"));
        side.put("link", "/vault/items/" + d.get("id"));
        List<Map<String, String>> f = new ArrayList<>();
        f.add(kv("الغرض", String.valueOf(d.get("purposeLabel"))));
        f.add(kv("الاستخدام", String.valueOf(d.get("usageLabel"))));
        f.add(kv("التصنيف", String.valueOf(d.get("category"))));
        f.add(kv("المدينة", String.valueOf(d.get("city"))));
        f.add(kv("الأحياء", String.valueOf(d.get("districts"))));
        f.add(kv("المساحة", String.valueOf(d.get("area"))));
        f.add(kv("السعر", String.valueOf(d.get("price"))));
        f.add(kv("الواجهات", String.valueOf(d.get("facades"))));
        f.add(kv("الشوارع", String.valueOf(d.get("streets"))));
        f.add(kv("متابعة", d.get("followUp") == null ? "—" : String.valueOf(d.get("followUp"))));
        f.add(kv("ملاحظات", d.get("notes") == null ? "—" : String.valueOf(d.get("notes"))));
        side.put("fields", f);
        List<Map<String, String>> contacts = new ArrayList<>();
        Map<String, String> c1 = kv("العميل", (d.get("clientName") == null ? "—" : d.get("clientName")) + (d.get("clientRole") == null ? "" : " (" + d.get("clientRole") + ")"));
        c1.put("phone", d.get("clientPhone") == null ? "" : String.valueOf(d.get("clientPhone")));
        c1.put("wa", d.get("clientWa") == null ? "" : String.valueOf(d.get("clientWa")));
        contacts.add(c1);
        Map<String, String> c2 = kv("المسوّق", String.valueOf(d.get("brokerName")));
        c2.put("phone", d.get("brokerPhone") == null ? "" : String.valueOf(d.get("brokerPhone")));
        String bd = d.get("brokerPhone") == null ? null : Phones.wa(String.valueOf(d.get("brokerPhone")));
        c2.put("wa", bd == null ? "" : bd);
        contacts.add(c2);
        side.put("contacts", contacts);
        side.put("all", new ArrayList<Map<String, String>>());
        return side;
    }

    private Map<String, Object> sideFromWa(Map<String, Object> r, long id, Spec sp, Map<Long, String> categoryNames,
                                           Map<String, String> cities) {
        boolean req = "request".equals(str(r.get("record_type")));
        Map<String, Object> side = new LinkedHashMap<>();
        side.put("title", (req ? "طلب واتساب #" : "عرض واتساب #") + id);
        side.put("subtitle", null);
        side.put("source", "سجلات الواتساب");
        side.put("badge", req ? "طلب" : "عرض");
        side.put("kind", req ? "request" : "offer");
        side.put("link", "/wa?open=" + id);
        List<Map<String, String>> f = new ArrayList<>();
        f.add(kv("الغرض", sp.purpose == null ? "—" : ("sale".equals(sp.purpose) ? "بيع" : "إيجار")));
        f.add(kv("التصنيف", sp.categoryId == null ? "—" : categoryNames.get(sp.categoryId)));
        f.add(kv("المدينة", str(r.get("city_name")) == null ? "—" : str(r.get("city_name"))));
        f.add(kv("الحي", str(r.get("district")) == null ? "—" : str(r.get("district"))));
        f.add(kv("المساحة", rng(sp.areaMin, sp.areaMax, " م²")));
        f.add(kv("السعر / الميزانية", rng(sp.priceMin, sp.priceMax, " ريال")));
        if (str(r.get("notes")) != null) f.add(kv("ملاحظات", cut(str(r.get("notes")), 400)));
        side.put("fields", f);
        String phone = str(r.get("contact_phone"));
        Map<String, String> c = kv("صاحب السجل", str(r.get("contact_name")));
        c.put("phone", phone == null ? "" : phone);
        c.put("wa", phone == null || Phones.wa(phone) == null ? "" : Phones.wa(phone));
        List<Map<String, String>> contacts = new ArrayList<>();
        contacts.add(c);
        side.put("contacts", contacts);
        side.put("all", new ArrayList<Map<String, String>>());
        return side;
    }

    private Map<String, Object> sideFromRow(String type, long id, Map<String, Object> r, Spec sp,
            Map<String, String> cities, Map<String, String> districts, Map<Long, String> categoryNames,
            Map<String, String> userNames, Map<String, String> userPhones) {
        Map<String, Object> side = new LinkedHashMap<>();
        boolean estate = "estate".equals(type);
        Object title = pick(r, new String[] {"title", "name", "ad_title", "advertisement_title"});
        side.put("title", (estate ? "عقار منشور #" : "طلب في التطبيق #") + id);
        side.put("subtitle", title == null ? null : title.toString());
        side.put("source", estate ? "التطبيق (منشور)" : "التطبيق (طلب عميل)");
        side.put("badge", estate ? "منشور" : "طلب");
        side.put("kind", estate ? "offer" : "request");
        side.put("link", estate ? "/estates/" + id : null);
        List<Map<String, String>> f = new ArrayList<>();
        f.add(kv("الغرض", sp.purpose == null ? "—" : ("sale".equals(sp.purpose) ? "بيع" : "إيجار")));
        f.add(kv("الاستخدام", usageLabel(sp.usage)));
        f.add(kv("التصنيف", sp.categoryId == null ? "—" : categoryNames.get(sp.categoryId)));
        Object cityRaw = cityRaw(pick(r, C_CITY), cities);
        f.add(kv("المدينة", cityRaw == null ? "—" : cityRaw.toString()));
        f.add(kv("الأحياء", districtDisplay(pick(r, C_DISTRICT), districts)));
        String area = rng(sp.areaMin, sp.areaMax, " م²");
        f.add(kv("المساحة", area));
        String price = rng(sp.priceMin, sp.priceMax, " ريال");
        f.add(kv("السعر / الميزانية", price));
        Object desc = pick(r, new String[] {"description", "details", "notes", "note", "comment"});
        if (desc != null) f.add(kv("الوصف", cut(desc.toString(), 400)));
        side.put("fields", f);

        List<Map<String, String>> contacts = new ArrayList<>();
        String uid = sp.userId == null ? null : String.valueOf(sp.userId);
        Object adv = pick(r, new String[] {"advertisername", "advertiser_name", "contact_name", "name"});
        String name = adv != null ? adv.toString() : (uid == null ? null : userNames.get(uid));
        String phone = uid == null ? null : userPhones.get(uid);
        Object rp = pick(r, new String[] {"phone", "mobile", "contact_phone", "advertiser_phone"});
        if (rp != null) phone = rp.toString();
        Map<String, String> c = kv(estate ? "المعلن" : "صاحب الطلب", name);
        c.put("phone", phone == null ? "" : phone);
        c.put("wa", phone == null || Phones.wa(phone) == null ? "" : Phones.wa(phone));
        contacts.add(c);
        side.put("contacts", contacts);

        List<Map<String, String>> all = new ArrayList<>();
        for (Map.Entry<String, Object> e : new java.util.TreeMap<>(r).entrySet()) {
            String k = e.getKey();
            if (e.getValue() == null || e.getValue().toString().trim().isEmpty()) continue;
            if (k.matches(".*(pass|token|secret|otp|fcm|remember).*")) continue;
            all.add(kv(k, cut(e.getValue().toString(), 200)));
        }
        side.put("all", all);
        return side;
    }

    /** Full two-sided view of one match, with the per-criterion breakdown. Returns null if the match is gone. */
    public Map<String, Object> detail(long matchId) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from vault_matches where id = ?", matchId);
        if (rows.isEmpty()) return null;
        Map<String, Object> m = lower(rows.get(0));
        long itemId = lng(m.get("vault_item_id"));
        String type = String.valueOf(m.get("counterpart_type"));
        long cpId = lng(m.get("counterpart_id"));

        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        Map<Long, String> categoryNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        Map<Long, String> groups = categoryGroups(categoryNames);
        Map<String, String> userNames = nameMap("select id as k, name as v from users");
        Map<String, String> userPhones = nameMap("select id as k, phone as v from users");

        Map<String, Object> itemDet = vault.details(itemId);
        if (itemDet == null) return null;
        List<Map<String, Object>> irows = jdbc.queryForList("select * from vault_items where id = ?", itemId);
        Spec itemSpec = vaultSpec(lower(irows.get(0)), cities, districts, groups);

        Spec cpSpec;
        Map<String, Object> right;
        if ("vault_item".equals(type)) {
            Map<String, Object> cd = vault.details(cpId);
            if (cd == null) return null;
            List<Map<String, Object>> crows = jdbc.queryForList("select * from vault_items where id = ?", cpId);
            cpSpec = vaultSpec(lower(crows.get(0)), cities, districts, groups);
            right = sideFromVault(cd);
        } else if (type.startsWith("wa_")) {
            List<Map<String, Object>> wrows = jdbc.queryForList("select * from wa_records where id = ?", cpId);
            if (wrows.isEmpty()) return null;
            Map<String, Object> wr = lower(wrows.get(0));
            cpSpec = waSpec(wr, cities, groups);
            right = sideFromWa(wr, cpId, cpSpec, categoryNames, cities);
        } else {
            List<Map<String, Object>> crows = jdbc.queryForList(
                    "select * from " + ("estate".equals(type) ? "estates" : "estate_requests") + " where id = ?", cpId);
            if (crows.isEmpty()) return null;
            Map<String, Object> cr = lower(crows.get(0));
            cpSpec = specFrom(cr, cities, districts, groups);
            if ("estate_request".equals(type)) mergeDistricts(cpSpec, cr, requestDistricts(districts));
            right = sideFromRow(type, cpId, cr, cpSpec, cities, districts, categoryNames, userNames, userPhones);
        }

        boolean itemIsRequest = "request".equals(String.valueOf(itemDet.get("kind")));
        Config cfg = loadConfig();
        Result res = itemIsRequest ? VaultMatcher.score(cpSpec, itemSpec, cfg) : VaultMatcher.score(itemSpec, cpSpec, cfg);

        Map<String, Object> out = new LinkedHashMap<>();
        int stored = ((Number) m.get("score")).intValue();
        int score = res == null ? stored : res.score;
        out.put("id", matchId);
        out.put("score", score);
        out.put("grade", score >= cfg.exactMin ? "exact" : "similar");
        out.put("gradeLabel", score >= cfg.exactMin ? "مطابق" : "شبيه");
        out.put("parts", res == null ? new ArrayList<>() : res.parts);
        out.put("reasons", String.valueOf(m.get("reasons")));
        out.put("stale", lng(m.get("stale")) != null && lng(m.get("stale")) == 1);
        out.put("changed", res == null);
        out.put("status", String.valueOf(m.get("status")));
        out.put("statusLabel", MSTATUS.getOrDefault(String.valueOf(m.get("status")), String.valueOf(m.get("status"))));
        out.put("left", sideFromVault(itemDet));
        out.put("right", right);
        out.put("purpose", itemSpec.purpose == null ? "—" : ("sale".equals(itemSpec.purpose) ? "بيع" : "إيجار"));
        out.put("city", itemDet.get("city"));
        out.put("created", m.get("created_at") == null ? "" : m.get("created_at").toString().substring(0, 10));
        return out;
    }

    private Spec vaultSpec(Map<String, Object> r, Map<String, String> cities, Map<String, String> districts, Map<Long, String> groups) {
        Spec s = new Spec();
        s.purpose = purpose(r.get("purpose"));
        s.categoryId = lng(r.get("category_id"));
        s.city = cityOf(r.get("city_id"), cities);
        addDistricts(s, r.get("district_ids"), districts);
        s.areaMin = dbl(r.get("area_min")); s.areaMax = dbl(r.get("area_max"));
        s.priceMin = dbl(r.get("price_min")); s.priceMax = dbl(r.get("price_max"));
        s.userId = lng(r.get("user_id"));
        s.usage = usage(r.get("usage_type"));
        s.categoryGroup = s.categoryId == null ? null : groups.get(s.categoryId);
        s.rooms = roomsFromText(str(r.get("notes")));
        return s;
    }

    // ------------------------------------------------------------------ suitable estates for an app request

    /** Published estates that fit one estate_requests row, best first. Used by the requests details view. */
    public List<Map<String, Object>> suitableFor(Map<String, Object> requestRow, int limit) {
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        Map<Long, String> categoryNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        Map<Long, String> groups = categoryGroups(categoryNames);
        Map<String, String> userNames = nameMap("select id as k, name as v from users");
        Map<String, String> userPhones = nameMap("select id as k, phone as v from users");
        Config cfg = loadConfig();
        Spec req = specFrom(lower(requestRow), cities, districts, groups);
        mergeDistricts(req, lower(requestRow), requestDistricts(districts));

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> raw : jdbc.queryForList(estateSelect())) {
            Map<String, Object> r = lower(raw);
            Spec es = specFrom(r, cities, districts, groups);
            Result res = VaultMatcher.score(es, req, cfg);
            if (res == null) continue;
            Map<String, Object> o = new LinkedHashMap<>();
            Long id = lng(r.get("id"));
            o.put("id", id);
            o.put("score", res.score);
            o.put("grade", res.grade);
            o.put("gradeLabel", "exact".equals(res.grade) ? "مطابق" : "شبيه");
            o.put("reasons", String.join("، ", res.reasons));
            Object cityRaw = pick(r, C_CITY) == null ? null : cityRaw(pick(r, C_CITY), cities);
            o.put("summary", summarize(es, categoryNames, cities, cityRaw));
            Object adv = r.get("advertisername");
            if (adv == null) adv = r.get("advertiser_name");
            String uid = es.userId == null ? null : String.valueOf(es.userId);
            o.put("contactName", adv != null ? adv.toString() : (uid == null ? null : userNames.get(uid)));
            String phone = uid == null ? null : userPhones.get(uid);
            o.put("contactPhone", phone);
            o.put("contactWa", Phones.waLink(phone, "مرحبًا، نتواصل معك من تطبيق أبعاد بخصوص عقارك. لدينا عميل مهتم بمواصفات مشابهة، هل ما زال متاحًا؟"));
            o.put("contactTel", Phones.tel(phone));
            o.put("type", "estate");
            o.put("typeLabel", "عقار منشور");
            o.put("url", "/estates/" + id);
            out.add(o);
        }
        for (Src v : loadVaultSources(cities, districts, groups, "offer")) {
            Result res = VaultMatcher.score(v.spec, req, cfg);
            if (res == null) continue;
            out.add(vaultEntry(v, res, categoryNames, cities, userNames, userPhones,
                    "مرحبًا، نتواصل معك من أبعاد بخصوص عقارك المسجل. لدينا عميل مهتم بمواصفات مشابهة، هل ما زال متاحًا؟"));
        }
        out.sort((a, b) -> Integer.compare((Integer) b.get("score"), (Integer) a.get("score")));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    // ------------------------------------------------------------------ app requests that match a published estate

    private static String rangeText(Double a, Double b, String unit) {
        DecimalFormat f = new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US));
        boolean ha = a != null && a > 0, hb = b != null && b > 0;
        if (!ha && !hb) return null;
        if (ha && hb && !a.equals(b)) return f.format(a) + " – " + f.format(b) + unit;
        return f.format(ha ? a : b) + unit;
    }

    /** For each estate id: {exact, similar} count of app requests that match it. */
    public Map<Long, int[]> requestCountsForEstates(java.util.Collection<Long> estateIds) {
        Map<Long, int[]> out = new HashMap<>();
        if (estateIds != null && estateIds.isEmpty()) return out;
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        Map<Long, String> categoryNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        Map<Long, String> groups = categoryGroups(categoryNames);
        Config cfg = loadConfig();
        Map<String, java.util.Set<String>> reqDistricts = requestDistricts(districts);
        List<Spec> requests = new ArrayList<>();
        for (Map<String, Object> raw : jdbc.queryForList("select * from estate_requests")) {
            Map<String, Object> r = lower(raw);
            Spec q = specFrom(r, cities, districts, groups);
            mergeDistricts(q, r, reqDistricts);
            requests.add(q);
        }
        for (Src v : loadVaultSources(cities, districts, groups, "request")) requests.add(v.spec);
        StringBuilder ph = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (estateIds != null) for (Long id : estateIds) { ph.append(ph.length() == 0 ? "?" : ",?"); args.add(id); }
        String sql = estateIds == null ? estateSelect() : estateSelect() + " where id in (" + ph + ")";
        for (Map<String, Object> raw : jdbc.queryForList(sql, args.toArray())) {
            Map<String, Object> r = lower(raw);
            Long id = lng(r.get("id"));
            if (id == null) continue;
            Spec es = specFrom(r, cities, districts, groups);
            int exact = 0, similar = 0;
            for (Spec q : requests) {
                Result res = VaultMatcher.score(es, q, cfg);
                if (res == null) continue;
                if ("exact".equals(res.grade)) exact++; else similar++;
            }
            out.put(id, new int[] {exact, similar});
        }
        return out;
    }

    private volatile Map<Long, int[]> allCountsCache;
    private volatile long allCountsAt;

    /**
     * Ids of estates by request-match status: any (exact or similar), exact (at least one exact),
     * similar (similar only), none. Counts for all estates are cached for one minute.
     */
    public java.util.Set<Long> estateIdsByMatch(String mode) {
        Map<Long, int[]> all = allCountsCache;
        if (all == null || System.currentTimeMillis() - allCountsAt > 60_000) {
            all = requestCountsForEstates(null);
            allCountsCache = all;
            allCountsAt = System.currentTimeMillis();
        }
        java.util.Set<Long> out = new java.util.HashSet<>();
        for (Map.Entry<Long, int[]> e : all.entrySet()) {
            int ex = e.getValue()[0], si = e.getValue()[1];
            boolean ok;
            switch (mode == null ? "" : mode) {
                case "any": ok = ex + si > 0; break;
                case "exact": ok = ex > 0; break;
                case "similar": ok = ex == 0 && si > 0; break;
                case "none": ok = ex + si == 0; break;
                default: return null;
            }
            if (ok) out.add(e.getKey());
        }
        return out;
    }

    // ------------------------------------------------------------------ WhatsApp records as a matching source

    private static String str(Object o) {
        return o == null || o.toString().isBlank() ? null : o.toString().trim();
    }

    private static final class Src {
        String type;                 // estate | estate_request | wa_offer | wa_request
        long id;
        Spec spec;
        Map<String, Object> row;
    }

    /** Open vault items of one kind ("offer" or "request") as matching sources. */
    private List<Src> loadVaultSources(Map<String, String> cities, Map<String, String> districts, Map<Long, String> groups, String kind) {
        List<Src> out = new ArrayList<>();
        try {
            for (Map<String, Object> raw : jdbc.queryForList(
                    "select * from vault_items where status in ('new','active','negotiating') and kind = ?", kind)) {
                Map<String, Object> r = lower(raw);
                Long id = lng(r.get("id"));
                if (id == null) continue;
                Src x = new Src();
                x.type = "request".equals(kind) ? "vault_request" : "vault_offer";
                x.id = id; x.row = r;
                x.spec = vaultSpec(r, cities, districts, groups);
                out.add(x);
            }
        } catch (RuntimeException ignored) {
            // vault_items missing
        }
        return out;
    }

    /** Result row for a vault item, with the keys the shared match card expects. */
    private Map<String, Object> vaultEntry(Src v, Result res, Map<Long, String> categoryNames, Map<String, String> cities,
                                           Map<String, String> userNames, Map<String, String> userPhones, String waText) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("type", v.type);
        o.put("typeLabel", "vault_request".equals(v.type) ? "ذاكرة عقار · طلب" : "ذاكرة عقار · عرض");
        o.put("id", v.id);
        o.put("score", res.score);
        o.put("grade", res.grade);
        o.put("gradeLabel", "exact".equals(res.grade) ? "مطابق" : "شبيه");
        o.put("reasons", String.join("، ", res.reasons));
        o.put("summary", summarize(v.spec, categoryNames, cities, cityRaw(v.row.get("city_id"), cities)));
        o.put("url", "/vault/items/" + v.id);
        String uid = v.spec.userId == null ? null : String.valueOf(v.spec.userId);
        String name = uid == null ? null : userNames.get(uid);
        String phone = uid == null ? null : userPhones.get(uid);
        o.put("contactName", name);
        o.put("contactPhone", phone);
        o.put("contactWa", Phones.waLink(phone, waText));
        o.put("contactTel", Phones.tel(phone));
        String client = str(v.row.get("client_name"));
        o.put("note", client == null ? null : "العميل: " + client + (str(v.row.get("client_phone")) == null ? "" : " · " + str(v.row.get("client_phone"))));
        return o;
    }

    // ------------------------------------------------------------------ unified list of every match

    private volatile List<Map<String, Object>> allCache;
    private volatile long allAt;
    private volatile boolean stateReady;
    private static final java.util.Set<String> PAIR_STATUS = new java.util.LinkedHashSet<>(
            java.util.Arrays.asList("new", "progress", "done", "failed", "dismissed"));
    /** General status of a match (shown with a colour): new, in progress, complete, failed, excluded. */
    public static final Map<String, String> PAIR_STATUS_LABELS = new LinkedHashMap<>();
    /** Status of each party (offer owner / request owner), tracked independently. */
    public static final Map<String, String> PARTY_STATUS_LABELS = new LinkedHashMap<>();
    static {
        PAIR_STATUS_LABELS.put("new", "جديدة");
        PAIR_STATUS_LABELS.put("progress", "تحت الإجراء");
        PAIR_STATUS_LABELS.put("done", "مكتملة");
        PAIR_STATUS_LABELS.put("failed", "فاشلة");
        PAIR_STATUS_LABELS.put("dismissed", "مستبعدة");
        PARTY_STATUS_LABELS.put("contacted", "تم الاتصال");
        PARTY_STATUS_LABELS.put("noanswer", "لم يرد");
        PARTY_STATUS_LABELS.put("progress", "تحت الإجراء");
        PARTY_STATUS_LABELS.put("waiting", "بانتظار الرد");
        PARTY_STATUS_LABELS.put("notinterested", "غير مهتم");
        PARTY_STATUS_LABELS.put("excluded", "مستبعد");
        PARTY_STATUS_LABELS.put("approved", "تمت الموافقة");
    }

    /** Settings changed: drop every cached count and list so the screens recompute with the new weights. */
    private void clearCaches() {
        allCache = null;
        allCountsCache = null;
        waCountsCache = null;
    }

    private void ensureState() {
        if (stateReady) return;
        jdbc.execute("create table if not exists match_pair_state (pair_key varchar(80) not null primary key,"
                + " status varchar(20) not null default 'new', note varchar(500) null,"
                + " offer_st varchar(20) null, request_st varchar(20) null,"
                + " updated_at datetime not null default current_timestamp) default charset=utf8mb4");
        for (String col : new String[] {"offer_st", "request_st"}) {
            Integer n = jdbc.queryForObject("select count(*) from information_schema.columns where table_schema = database()"
                    + " and table_name = 'match_pair_state' and column_name = ?", Integer.class, col);
            if (n == null || n == 0) jdbc.execute("alter table match_pair_state add column " + col + " varchar(20) null");
        }
        jdbc.update("update match_pair_state set status = 'progress' where status = 'contacted'");
        jdbc.execute("create table if not exists match_refs (seq bigint not null auto_increment primary key,"
                + " pair_key varchar(80) not null, yr smallint not null, created_at datetime not null default current_timestamp,"
                + " unique key uq_match_refs_key (pair_key)) engine=InnoDB default charset=utf8mb4");
        stateReady = true;
    }

    private Map<String, String> loadRefs() {
        Map<String, String> m = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("select pair_key, yr, seq from match_refs")) {
            m.put(String.valueOf(r.get("pair_key")),
                    "M-" + r.get("yr") + "-" + String.format("%04d", ((Number) r.get("seq")).longValue()));
        }
        return m;
    }

    /** Gives every pair a permanent reference number (M-2027-0001...), oldest first, and puts it in each row. */
    private void attachRefs(List<Map<String, Object>> out) {
        Map<String, String> refs = new HashMap<>();
        try {
            ensureState();
            refs = loadRefs();
            List<Map<String, Object>> sorted = new ArrayList<>(out);
            sorted.sort(java.util.Comparator.comparingLong(e -> (Long) e.get("ts")));
            List<String> missing = new ArrayList<>();
            for (Map<String, Object> e : sorted) {
                String k = (String) e.get("key");
                if (!refs.containsKey(k)) missing.add(k);
            }
            if (!missing.isEmpty()) {
                final int yr = java.time.Year.now().getValue();
                jdbc.batchUpdate("insert ignore into match_refs (pair_key, yr) values (?, ?)", missing, 500,
                        (ps, k) -> { ps.setString(1, k); ps.setInt(2, yr); });
                refs = loadRefs();
            }
        } catch (RuntimeException ignored) {
            // no reference numbers this round; the list still works
        }
        for (Map<String, Object> e : out) e.put("ref", refs.getOrDefault((String) e.get("key"), ""));
    }

    private Map<String, Map<String, String>> pairRows() {
        Map<String, Map<String, String>> m = new HashMap<>();
        try {
            ensureState();
            for (Map<String, Object> r : jdbc.queryForList(
                    "select pair_key, status, note, offer_st, request_st from match_pair_state")) {
                Map<String, String> x = new HashMap<>();
                x.put("status", str(r.get("status")));
                x.put("note", str(r.get("note")));
                x.put("offerSt", str(r.get("offer_st")));
                x.put("requestSt", str(r.get("request_st")));
                m.put(String.valueOf(r.get("pair_key")), x);
            }
        } catch (RuntimeException ignored) { }
        return m;
    }

    private static long tsOf(Object o) {
        if (o == null) return 0;
        if (o instanceof java.util.Date) return ((java.util.Date) o).getTime();
        if (o instanceof java.time.LocalDateTime) return ((java.time.LocalDateTime) o).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        String t = o.toString().trim().replace('T', ' ');
        try {
            return Timestamp.valueOf(t.length() >= 19 ? t.substring(0, 19) : t + " 00:00:00").getTime();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String dayOf(long ts) {
        if (ts <= 0) return null;
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new java.util.Date(ts));
    }

    /** One side of a match as the list and the details show it. */
    private Map<String, Object> srcInfo(Src x, WaCtx c, boolean offerSide) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> r = x.row;
        String name = null, phone = null, url = null, label;
        Object cityRaw;
        switch (x.type) {
            case "estate": {
                label = "عقار منشور";
                Object adv = r.get("advertisername");
                if (adv == null) adv = r.get("advertiser_name");
                String uid = x.spec.userId == null ? null : String.valueOf(x.spec.userId);
                name = adv != null ? adv.toString() : (uid == null ? null : c.userNames.get(uid));
                phone = uid == null ? null : c.userPhones.get(uid);
                url = "/estates/" + x.id;
                cityRaw = pick(r, C_CITY) == null ? null : cityRaw(pick(r, C_CITY), c.cities);
                break;
            }
            case "estate_request": {
                label = "طلب في التطبيق";
                String uid = x.spec.userId == null ? null : String.valueOf(x.spec.userId);
                name = uid == null ? null : c.userNames.get(uid);
                phone = uid == null ? null : c.userPhones.get(uid);
                url = "/requests";
                cityRaw = pick(r, C_CITY) == null ? null : cityRaw(pick(r, C_CITY), c.cities);
                break;
            }
            case "wa_offer": case "wa_request": {
                label = "wa_request".equals(x.type) ? "واتساب · طلب" : "واتساب · عرض";
                name = str(r.get("contact_name"));
                phone = str(r.get("contact_phone"));
                url = "/wa?open=" + x.id;
                cityRaw = str(r.get("city_name"));
                break;
            }
            default: {
                label = "vault_request".equals(x.type) ? "ذاكرة عقار · طلب" : "ذاكرة عقار · عرض";
                String uid = x.spec.userId == null ? null : String.valueOf(x.spec.userId);
                name = uid == null ? null : c.userNames.get(uid);
                phone = uid == null ? null : c.userPhones.get(uid);
                url = "/vault/items/" + x.id;
                cityRaw = cityRaw(r.get("city_id"), c.cities);
            }
        }
        long ts = tsOf(r.get("created_at"));
        m.put("type", x.type);
        m.put("typeLabel", label);
        m.put("id", x.id);
        m.put("summary", summarize(x.spec, c.categoryNames, c.cities, cityRaw));
        m.put("name", name);
        m.put("phone", phone);
        m.put("wa", phone == null ? null : Phones.waLink(phone, offerSide
                ? "مرحبًا، لدينا عميل مهتم بمواصفات عقارك. هل ما زال متاحًا؟"
                : "مرحبًا، لدينا عقار قد يناسب طلبك. هل ما زلت مهتمًا؟"));
        m.put("tel", phone == null ? null : Phones.tel(phone));
        m.put("url", url);
        m.put("ts", ts);
        m.put("created", dayOf(ts));
        return m;
    }

    private List<Map<String, String>> sideFields(Src x, WaCtx c) {
        Spec sp = x.spec;
        List<Map<String, String>> f = new ArrayList<>();
        f.add(kv("الغرض", sp.purpose == null ? null : ("sale".equals(sp.purpose) ? "بيع" : "إيجار")));
        f.add(kv("التصنيف", sp.categoryId == null ? null : c.categoryNames.get(sp.categoryId)));
        f.add(kv("المدينة", sp.city));
        f.add(kv("الأحياء", sp.districts.isEmpty() ? null : String.join("، ", sp.districts)));
        f.add(kv("المساحة", rng(sp.areaMin, sp.areaMax, " م²")));
        f.add(kv("السعر / الميزانية", rng(sp.priceMin, sp.priceMax, " ريال")));
        f.add(kv("الاستخدام", usageLabel(sp.usage)));
        f.add(kv("غرف النوم", sp.rooms == null ? null : String.valueOf(sp.rooms)));
        Object notes = pick(x.row, new String[] {"notes", "description", "details", "note"});
        if (notes != null) f.add(kv("ملاحظات", cut(notes.toString(), 600)));
        return f;
    }

    /** Every offer/request pair across estates, app requests, WhatsApp records and the vault. Cached for a minute. */
    public synchronized List<Map<String, Object>> allMatches() {
        long now = System.currentTimeMillis();
        if (allCache != null && now - allAt < 60_000) return allCache;
        WaCtx c = waContext();
        List<Src> offers = new ArrayList<>(c.estates);
        offers.addAll(c.waOffers);
        offers.addAll(c.vaultOffers);
        List<Src> reqs = new ArrayList<>(c.requests);
        reqs.addAll(c.waRequests);
        reqs.addAll(c.vaultRequests);
        Map<String, List<Src>> byKey = new HashMap<>();
        for (Src q : reqs) {
            if (q.spec.city == null) continue;
            byKey.computeIfAbsent((q.spec.purpose == null ? "*" : q.spec.purpose) + "|" + q.spec.city, k -> new ArrayList<>()).add(q);
        }
        Map<String, Map<String, Object>> infoCache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Src o : offers) {
            if (o.spec.purpose == null || o.spec.city == null) continue;
            List<Src> pool = new ArrayList<>();
            List<Src> exactPool = byKey.get(o.spec.purpose + "|" + o.spec.city), openPool = byKey.get("*|" + o.spec.city);
            if (exactPool != null) pool.addAll(exactPool);
            if (openPool != null) pool.addAll(openPool);
            if (pool.isEmpty()) continue;
            for (Src q : pool) {
                boolean bothVault = o.type.startsWith("vault_") && q.type.startsWith("vault_");
                if (bothVault && o.spec.userId != null && o.spec.userId.equals(q.spec.userId)) continue;
                Result res = VaultMatcher.score(o.spec, q.spec, c.cfg);
                if (res == null) continue;
                Map<String, Object> e = new LinkedHashMap<>();
                String ok = o.type + ":" + o.id, qk = q.type + ":" + q.id;
                e.put("key", ok + "|" + qk);
                e.put("offer", infoCache.computeIfAbsent("o" + ok, k -> srcInfo(o, c, true)));
                e.put("request", infoCache.computeIfAbsent("r" + qk, k -> srcInfo(q, c, false)));
                e.put("score", res.score);
                e.put("grade", res.score >= c.cfg.exactMin ? "exact" : "similar");
                e.put("gradeLabel", res.score >= c.cfg.exactMin ? "مطابق" : "شبيه");
                e.put("reasons", String.join("، ", res.reasons));
                long ts = Math.max((Long) ((Map<String, Object>) e.get("offer")).get("ts"), (Long) ((Map<String, Object>) e.get("request")).get("ts"));
                e.put("ts", ts);
                e.put("created", dayOf(ts));
                e.put("_o", o);
                e.put("_q", q);
                e.put("_c", c);
                e.put("_res", res);
                out.add(e);
            }
        }
        out.sort((a, b) -> {
            int d = Integer.compare((Integer) b.get("score"), (Integer) a.get("score"));
            return d != 0 ? d : Long.compare((Long) b.get("ts"), (Long) a.get("ts"));
        });
        attachRefs(out);
        allCache = out;
        allAt = now;
        return out;
    }

    private Map<String, String> pairStates() {
        Map<String, String> m = new HashMap<>();
        try {
            ensureState();
            for (Map<String, Object> r : jdbc.queryForList("select pair_key, status from match_pair_state")) {
                m.put(String.valueOf(r.get("pair_key")), String.valueOf(r.get("status")));
            }
        } catch (RuntimeException ignored) { }
        return m;
    }

    private Map<String, String> pairNotes() {
        Map<String, String> m = new HashMap<>();
        try {
            ensureState();
            for (Map<String, Object> r : jdbc.queryForList("select pair_key, note from match_pair_state where note is not null")) {
                m.put(String.valueOf(r.get("pair_key")), String.valueOf(r.get("note")));
            }
        } catch (RuntimeException ignored) { }
        return m;
    }

    private static boolean srcIs(String filter, String type) {
        if (filter == null || filter.isEmpty()) return true;
        if ("wa".equals(filter)) return type.startsWith("wa_");
        if ("vault".equals(filter)) return type.startsWith("vault_");
        if ("estate".equals(filter)) return "estate".equals(type);
        if ("app".equals(filter)) return "estate_request".equals(type);
        return true;
    }

    /** Filtered, paged view of allMatches(). Filters: grade, offerSrc, requestSrc, status, q, created, sort. */
    public Map<String, Object> allMatchesPage(Map<String, String> f, int page, int size) {
        List<Map<String, Object>> all = allMatches();
        Map<String, Map<String, String>> st8 = pairRows();
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String k : PAIR_STATUS_LABELS.keySet()) byStatus.put(k, 0);
        String grade = f.get("grade"), os = f.get("offerSrc"), rs = f.get("requestSrc"), st = f.get("status"), created = f.get("created");
        String q = f.get("q") == null ? "" : f.get("q").trim().toLowerCase(Locale.ROOT);
        long from = 0;
        java.time.LocalDate today = java.time.LocalDate.now();
        java.time.ZoneId z = java.time.ZoneId.systemDefault();
        long to = Long.MAX_VALUE;
        if ("today".equals(created)) from = today.atStartOfDay(z).toInstant().toEpochMilli();
        else if ("yesterday".equals(created)) { from = today.minusDays(1).atStartOfDay(z).toInstant().toEpochMilli(); to = today.atStartOfDay(z).toInstant().toEpochMilli(); }
        else if ("week".equals(created)) from = today.minusDays(6).atStartOfDay(z).toInstant().toEpochMilli();
        else if ("month".equals(created)) from = today.withDayOfMonth(1).atStartOfDay(z).toInstant().toEpochMilli();
        else if ("30".equals(created)) from = today.minusDays(29).atStartOfDay(z).toInstant().toEpochMilli();
        else if ("90".equals(created)) from = today.minusDays(89).atStartOfDay(z).toInstant().toEpochMilli();
        List<Map<String, Object>> rows = new ArrayList<>();
        int exact = 0, similar = 0, fresh = 0;
        for (Map<String, Object> e : all) {
            String key = (String) e.get("key");
            Map<String, String> sr = st8.getOrDefault(key, java.util.Collections.<String, String>emptyMap());
            String status = sr.get("status") == null ? "new" : sr.get("status");
            byStatus.merge(status, 1, Integer::sum);
            Map<String, Object> o = (Map<String, Object>) e.get("offer"), r = (Map<String, Object>) e.get("request");
            if (!srcIs(os, (String) o.get("type")) || !srcIs(rs, (String) r.get("type"))) continue;
            if (st == null || st.isEmpty()) { if ("dismissed".equals(status)) continue; }
            else if (!"all".equals(st) && !st.equals(status)) continue;
            long ts = (Long) e.get("ts");
            if (from > 0 && (ts < from || ts >= to)) continue;
            if (!q.isEmpty()) {
                String hay = (String.valueOf(o.get("name")) + " " + o.get("phone") + " " + o.get("summary") + " "
                        + r.get("name") + " " + r.get("phone") + " " + r.get("summary") + " " + e.get("reasons")
                        + " " + e.get("ref") + " " + sr.get("note")).toLowerCase(Locale.ROOT);
                if (!hay.contains(q)) continue;
            }
            boolean ex = "exact".equals(e.get("grade"));
            if (ex) exact++; else similar++;
            if ("new".equals(status)) fresh++;
            if ("exact".equals(grade) && !ex) continue;
            if ("similar".equals(grade) && ex) continue;
            Map<String, Object> row = new LinkedHashMap<>(e);
            row.keySet().removeIf(k -> k.startsWith("_"));
            row.put("status", status);
            row.put("statusLabel", PAIR_STATUS_LABELS.getOrDefault(status, status));
            row.put("note", sr.get("note") == null ? "" : sr.get("note"));
            row.put("offerSt", sr.get("offerSt") == null ? "" : sr.get("offerSt"));
            row.put("requestSt", sr.get("requestSt") == null ? "" : sr.get("requestSt"));
            rows.add(row);
        }
        if ("new".equals(f.get("sort"))) rows.sort((a, b) -> Long.compare((Long) b.get("ts"), (Long) a.get("ts")));
        int total = rows.size();
        int pages = Math.max(1, (total + size - 1) / size);
        int p = Math.min(Math.max(0, page), pages - 1);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", new ArrayList<>(rows.subList(p * size, Math.min(total, p * size + size))));
        out.put("total", total);
        out.put("page", p);
        out.put("pages", pages);
        out.put("exact", exact);
        out.put("similar", similar);
        out.put("fresh", fresh);
        out.put("byStatus", byStatus);
        out.put("all", all.size());
        return out;
    }

    /** Both sides of one pair with the criterion breakdown; null if the pair no longer exists. */
    public Map<String, Object> allMatchDetail(String key) {
        for (Map<String, Object> e : allMatches()) {
            if (!key.equals(e.get("key"))) continue;
            Src o = (Src) e.get("_o"), q = (Src) e.get("_q");
            WaCtx c = (WaCtx) e.get("_c");
            Result res = (Result) e.get("_res");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("key", key);
            d.put("ref", e.get("ref"));
            d.put("score", e.get("score"));
            d.put("grade", e.get("grade"));
            d.put("gradeLabel", e.get("gradeLabel"));
            d.put("reasons", e.get("reasons"));
            d.put("offer", e.get("offer"));
            d.put("request", e.get("request"));
            d.put("offerFields", sideFields(o, c));
            d.put("requestFields", sideFields(q, c));
            List<Map<String, Object>> parts = new ArrayList<>();
            for (VaultMatcher.Part pt : res.parts) {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("label", pt.label);
                pm.put("got", pt.gotRounded());
                pm.put("max", pt.max);
                pm.put("percent", pt.percent());
                pm.put("level", pt.level);
                pm.put("note", pt.note);
                parts.add(pm);
            }
            d.put("parts", parts);
            String status = "new", note = null;
            try {
                ensureState();
                List<Map<String, Object>> rs = jdbc.queryForList("select status, note from match_pair_state where pair_key = ?", key);
                if (!rs.isEmpty()) { status = String.valueOf(rs.get(0).get("status")); note = str(rs.get(0).get("note")); }
            } catch (RuntimeException ignored) { }
            d.put("status", status);
            d.put("note", note);
            d.put("statuses", PAIR_STATUS_LABELS);
            return d;
        }
        return null;
    }

    public boolean setPairStatus(String key, String status, String note, String offerSt, String requestSt) {
        if (key == null || key.length() > 80 || !PAIR_STATUS.contains(status)) return false;
        String os = offerSt == null || offerSt.isBlank() ? null : offerSt.trim();
        String rs = requestSt == null || requestSt.isBlank() ? null : requestSt.trim();
        if ((os != null && !PARTY_STATUS_LABELS.containsKey(os)) || (rs != null && !PARTY_STATUS_LABELS.containsKey(rs))) return false;
        ensureState();
        jdbc.update("insert into match_pair_state (pair_key, status, note, offer_st, request_st, updated_at) values (?,?,?,?,?, now())"
                + " on duplicate key update status = values(status), note = values(note),"
                + " offer_st = values(offer_st), request_st = values(request_st), updated_at = now()",
                key, status, note == null || note.isBlank() ? null : cut(note.trim(), 500), os, rs);
        return true;
    }

    private static final class WaCtx {
        Map<String, String> cities, districts;
        Map<Long, String> categoryNames, groups;
        Map<String, String> userNames, userPhones;
        Config cfg;
        List<Src> estates = new ArrayList<>(), requests = new ArrayList<>(), waOffers = new ArrayList<>(), waRequests = new ArrayList<>();
        List<Src> vaultOffers = new ArrayList<>(), vaultRequests = new ArrayList<>();
    }

    /** Spec of a WhatsApp record. The city comes from city_name only: the bot's city_id is not trusted to match ours. */
    private Spec waSpec(Map<String, Object> m, Map<String, String> cities, Map<Long, String> groups) {
        Spec s = new Spec();
        s.purpose = purpose(m.get("deal"));
        s.categoryId = lng(m.get("category_id"));
        s.categoryGroup = s.categoryId == null ? null : groups.get(s.categoryId);
        String cn = str(m.get("city_name"));
        s.city = cn == null ? null : textCity(cn, cities);
        String d = str(m.get("district"));
        if (d != null) {
            String n = VaultMatcher.norm(d);
            if (n != null) s.districts.add(n);
        }
        String ex = str(m.get("extra_districts"));
        if (ex != null) {
            for (String t : ex.split("[,،;|]+")) {
                String n = VaultMatcher.norm(t);
                if (n != null) s.districts.add(n);
            }
        }
        boolean request = "request".equals(str(m.get("record_type")));
        Double area = dbl(m.get("area")), aMin = dbl(m.get("area_min")), aMax = dbl(m.get("area_max"));
        Double price = dbl(m.get("price")), pMin = dbl(m.get("price_min")), pMax = dbl(m.get("price_max"));
        if ("per_m2".equals(str(m.get("price_type")))) {
            Double basis = area != null ? area : (aMax != null ? aMax : aMin);
            if (basis == null) {
                price = null; pMin = null; pMax = null;
            } else {
                if (price != null) price = price * basis;
                if (pMin != null) pMin = pMin * basis;
                if (pMax != null) pMax = pMax * basis;
            }
        }
        if (request) {
            s.priceMin = pMin;
            s.priceMax = pMax != null ? pMax : price;       // a single number in a request is the ceiling
            s.areaMin = aMin != null ? aMin : (aMax == null ? area : null);
            s.areaMax = aMax != null ? aMax : area;
        } else {
            Double p = price != null ? price : (pMax != null ? pMax : pMin);
            s.priceMin = p; s.priceMax = p;
            Double a = area != null ? area : (aMax != null ? aMax : aMin);
            s.areaMin = a; s.areaMax = a;
        }
        s.usage = usage(m.get("usage_type"));
        Double rm = dbl(m.get("rooms"));
        s.rooms = rm != null && rm > 0 ? (Integer) (int) Math.round(rm) : roomsFromText(str(m.get("notes")));
        return s;
    }

    private WaCtx waContext() {
        return waContext(false);
    }

    private WaCtx waContext(boolean includeHidden) {
        WaCtx c = new WaCtx();
        c.cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        c.districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        c.categoryNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            c.categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        c.groups = categoryGroups(c.categoryNames);
        c.userNames = nameMap("select id as k, name as v from users");
        c.userPhones = nameMap("select id as k, phone as v from users");
        c.cfg = loadConfig();
        for (Map<String, Object> raw : jdbc.queryForList(estateSelect())) {
            Map<String, Object> r = lower(raw);
            Long id = lng(r.get("id"));
            if (id == null) continue;
            Src x = new Src(); x.type = "estate"; x.id = id; x.row = r;
            x.spec = specFrom(r, c.cities, c.districts, c.groups);
            c.estates.add(x);
        }
        Map<String, java.util.Set<String>> reqDistricts = requestDistricts(c.districts);
        for (Map<String, Object> raw : jdbc.queryForList("select * from estate_requests")) {
            Map<String, Object> r = lower(raw);
            Long id = lng(r.get("id"));
            if (id == null) continue;
            Src x = new Src(); x.type = "estate_request"; x.id = id; x.row = r;
            x.spec = specFrom(r, c.cities, c.districts, c.groups);
            mergeDistricts(x.spec, r, reqDistricts);
            c.requests.add(x);
        }
        c.vaultOffers = loadVaultSources(c.cities, c.districts, c.groups, "offer");
        c.vaultRequests = loadVaultSources(c.cities, c.districts, c.groups, "request");
        try {
            for (Map<String, Object> raw : jdbc.queryForList(
                    "select * from wa_records where deleted = 0 and is_complete = 1 and admin_status <> 'dismissed'")) {
                Map<String, Object> r = lower(raw);
                Long id = lng(r.get("id"));
                if (id == null) continue;
                Src x = new Src(); x.id = id; x.row = r;
                x.spec = waSpec(r, c.cities, c.groups);
                if ("request".equals(str(r.get("record_type")))) { x.type = "wa_request"; c.waRequests.add(x); }
                else { x.type = "wa_offer"; c.waOffers.add(x); }
            }
        } catch (RuntimeException ignored) {
            // wa_records not created yet
        }
        if (!includeHidden) {
            java.util.Set<String> hidden = deletedKeys();
            if (!hidden.isEmpty()) {
                for (List<Src> l : java.util.Arrays.asList(c.estates, c.requests, c.waOffers, c.waRequests, c.vaultOffers, c.vaultRequests)) {
                    l.removeIf(x -> hidden.contains(x.type + ":" + x.id));
                }
            }
        }
        return c;
    }

    /** Counterparts of one WhatsApp record: offers meet requests, requests meet offers. */
    private List<Object[]> waPairs(WaCtx c, Src w) {
        List<Object[]> out = new ArrayList<>();
        if ("wa_offer".equals(w.type)) {
            for (Src q : c.requests) addPair(out, w, q, VaultMatcher.score(w.spec, q.spec, c.cfg));
            for (Src q : c.waRequests) if (q.id != w.id) addPair(out, w, q, VaultMatcher.score(w.spec, q.spec, c.cfg));
            for (Src q : c.vaultRequests) addPair(out, w, q, VaultMatcher.score(w.spec, q.spec, c.cfg));
        } else {
            for (Src o : c.estates) addPair(out, o, w, VaultMatcher.score(o.spec, w.spec, c.cfg));
            for (Src o : c.waOffers) if (o.id != w.id) addPair(out, o, w, VaultMatcher.score(o.spec, w.spec, c.cfg));
            for (Src o : c.vaultOffers) addPair(out, o, w, VaultMatcher.score(o.spec, w.spec, c.cfg));
        }
        return out;
    }

    private static void addPair(List<Object[]> out, Src offer, Src request, Result r) {
        if (r != null) out.add(new Object[] {offer, request, r});
    }

    private volatile Map<Long, int[]> waCountsCache;
    private volatile long waCountsAt;

    /** {exact, similar} per WhatsApp record id (complete, not dismissed, not deleted). Cached for one minute. */
    public Map<Long, int[]> waCounts() {
        Map<Long, int[]> cached = waCountsCache;
        if (cached != null && System.currentTimeMillis() - waCountsAt < 60_000) return cached;
        Map<Long, int[]> out = new HashMap<>();
        try {
            WaCtx c = waContext();
            List<Src> all = new ArrayList<>(c.waOffers);
            all.addAll(c.waRequests);
            for (Src w : all) {
                int ex = 0, si = 0;
                for (Object[] p : waPairs(c, w)) {
                    if ("exact".equals(((Result) p[2]).grade)) ex++; else si++;
                }
                out.put(w.id, new int[] {ex, si});
            }
        } catch (RuntimeException e) {
            log.warn("wa counts failed: {}", e.getMessage());
        }
        waCountsCache = out;
        waCountsAt = System.currentTimeMillis();
        return out;
    }

    /** Matches of one WhatsApp record, best first, with contact details of the other side. */
    public List<Map<String, Object>> waMatches(long waId, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        WaCtx c = waContext();
        Src w = null;
        for (Src x : c.waOffers) if (x.id == waId) w = x;
        for (Src x : c.waRequests) if (x.id == waId) w = x;
        if (w == null) return out;
        boolean iAmOffer = "wa_offer".equals(w.type);
        for (Object[] p : waPairs(c, w)) {
            Src other = iAmOffer ? (Src) p[1] : (Src) p[0];
            Result res = (Result) p[2];
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("type", other.type);
            o.put("id", other.id);
            o.put("score", res.score);
            o.put("grade", res.grade);
            o.put("gradeLabel", "exact".equals(res.grade) ? "مطابق" : "شبيه");
            o.put("reasons", String.join("، ", res.reasons));
            Object cityRaw = pick(other.row, C_CITY) == null ? null : cityRaw(pick(other.row, C_CITY), c.cities);
            String name = null, phone = null, label, url = null;
            if ("estate".equals(other.type)) {
                label = "عقار منشور";
                url = "/estates/" + other.id;
                Object adv = other.row.get("advertisername");
                if (adv == null) adv = other.row.get("advertiser_name");
                String uid = other.spec.userId == null ? null : String.valueOf(other.spec.userId);
                name = adv != null ? adv.toString() : (uid == null ? null : c.userNames.get(uid));
                phone = uid == null ? null : c.userPhones.get(uid);
            } else if ("estate_request".equals(other.type)) {
                label = "طلب في التطبيق";
                String uid = other.spec.userId == null ? null : String.valueOf(other.spec.userId);
                name = uid == null ? null : c.userNames.get(uid);
                Object cp = other.row.get("contact_phone");
                phone = cp != null && !cp.toString().isBlank() ? cp.toString() : (uid == null ? null : c.userPhones.get(uid));
            } else if (other.type.startsWith("vault_")) {
                out.add(vaultEntry(other, res, c.categoryNames, c.cities, c.userNames, c.userPhones,
                        "مرحبًا، لدينا ما قد يناسب " + (iAmOffer ? "طلبك" : "عرضك") + " في أبعاد. هل ما زلت مهتمًا؟"));
                continue;
            } else {
                label = "سجل واتساب";
                url = "/wa?open=" + other.id;
                name = str(other.row.get("contact_name"));
                phone = str(other.row.get("contact_phone"));
                cityRaw = str(other.row.get("city_name"));
            }
            o.put("typeLabel", label);
            o.put("url", url);
            String summary = summarize(other.spec, c.categoryNames, c.cities, cityRaw);
            if (other.type.startsWith("wa_") && str(other.row.get("property_type")) != null && other.spec.categoryId == null) {
                summary = WaRecordService.propertyLabel(str(other.row.get("property_type"))) + (summary.isEmpty() ? "" : " · " + summary);
            }
            o.put("summary", summary);
            o.put("contactName", name);
            o.put("contactPhone", phone);
            o.put("contactWa", Phones.waLink(phone, "مرحبًا" + (name == null ? "" : " " + name)
                    + "، لدينا ما قد يناسب " + (iAmOffer ? "طلبك" : "عرضك") + " في أبعاد. هل ما زلت مهتمًا؟"));
            o.put("contactTel", Phones.tel(phone));
            out.add(o);
        }
        out.sort((a, b) -> Integer.compare((Integer) b.get("score"), (Integer) a.get("score")));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /** Short description of one estate, shown at the top of the matching-requests window. */
    public Map<String, Object> estateSummary(long estateId) {
        Map<String, Object> o = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("select * from estates where id = ?", estateId);
            if (rows.isEmpty()) return o;
            Map<String, Object> r = lower(rows.get(0));
            o.put("title", r.get("short_description"));
            o.put("category", r.get("category_name"));
            o.put("purpose", r.get("advertisement_type"));
            o.put("city", r.get("city"));
            o.put("districts", r.get("districts"));
            o.put("price", r.get("price"));
            o.put("space", r.get("space"));
        } catch (RuntimeException ignored) { }
        return o;
    }

    /** The app requests that match one estate, best first, with requester contact details. */
    public List<Map<String, Object>> requestsForEstate(long estateId, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> rows = jdbc.queryForList("select * from estates where id = ?", estateId);
        if (rows.isEmpty()) return out;
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        Map<Long, String> categoryNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        Map<Long, String> groups = categoryGroups(categoryNames);
        Map<String, String> userNames = nameMap("select id as k, name as v from users");
        Map<String, String> userPhones = nameMap("select id as k, phone as v from users");
        Config cfg = loadConfig();
        Map<String, java.util.Set<String>> reqDistricts = requestDistricts(districts);
        Map<String, Object> er = lower(rows.get(0));
        Spec es = specFrom(er, cities, districts, groups);
        Object title = er.get("short_description");
        String waText = "مرحبًا، لدينا عقار قد يناسب طلبك في تطبيق أبعاد"
                + (title == null ? "" : ": " + title.toString().trim()) + " (رقم " + estateId + ").";

        for (Map<String, Object> raw : jdbc.queryForList("select * from estate_requests")) {
            Map<String, Object> r = lower(raw);
            Spec q = specFrom(r, cities, districts, groups);
            mergeDistricts(q, r, reqDistricts);
            Result res = VaultMatcher.score(es, q, cfg);
            if (res == null) continue;
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", lng(r.get("id")));
            o.put("score", res.score);
            o.put("grade", res.grade);
            o.put("gradeLabel", "exact".equals(res.grade) ? "مطابق" : "شبيه");
            o.put("reasons", String.join("، ", res.reasons));
            o.put("purpose", q.purpose == null ? null : ("sale".equals(q.purpose) ? "بيع" : "إيجار"));
            o.put("category", q.categoryId == null ? null : categoryNames.get(q.categoryId));
            Object cityRaw = pick(r, C_CITY) == null ? null : cityRaw(pick(r, C_CITY), cities);
            o.put("city", cityRaw == null ? q.city : cityRaw.toString());
            o.put("districts", q.districts.isEmpty() ? null : String.join("، ", q.districts));
            o.put("price", rangeText(q.priceMin, q.priceMax, " ر.س"));
            o.put("area", rangeText(q.areaMin, q.areaMax, " م²"));
            o.put("usage", q.usage);
            Object notes = r.get("notes");
            o.put("notes", notes == null || notes.toString().isBlank() ? null : notes.toString());
            Object created = r.get("created_at");
            o.put("created", created == null ? null : created.toString().substring(0, Math.min(10, created.toString().length())));
            String uid = q.userId == null ? null : String.valueOf(q.userId);
            Object cp = r.get("contact_phone");
            String phone = cp != null && !cp.toString().isBlank() ? cp.toString() : (uid == null ? null : userPhones.get(uid));
            String name = uid == null ? null : userNames.get(uid);
            o.put("name", name);
            o.put("phone", phone);
            o.put("wa", Phones.waLink(phone, "مرحبًا" + (name == null ? "" : " " + name) + "، " + waText.substring("مرحبًا، ".length())));
            o.put("tel", Phones.tel(phone));
            o.put("type", "estate_request");
            o.put("typeLabel", "طلب في التطبيق");
            o.put("contactName", name);
            o.put("contactPhone", phone);
            o.put("contactWa", o.get("wa"));
            o.put("contactTel", o.get("tel"));
            o.put("summary", summarize(q, categoryNames, cities, cityRaw == null ? q.city : cityRaw));
            o.put("note", notes == null || notes.toString().isBlank() ? null : notes.toString());
            o.put("url", null);
            out.add(o);
        }
        for (Src v : loadVaultSources(cities, districts, groups, "request")) {
            Result res = VaultMatcher.score(es, v.spec, cfg);
            if (res == null) continue;
            out.add(vaultEntry(v, res, categoryNames, cities, userNames, userPhones, waText));
        }
        out.sort((a, b) -> Integer.compare((Integer) b.get("score"), (Integer) a.get("score")));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    // ------------------------------------------------------------------ match counts per app request

    /** For each request row: how many published estates match (exact) or resemble (similar) it. Key is the row id as text. */
    public Map<String, int[]> countFor(List<Map<String, Object>> requestRows) {
        Map<String, int[]> out = new HashMap<>();
        if (requestRows.isEmpty()) return out;
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        Map<Long, String> categoryNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        Map<Long, String> groups = categoryGroups(categoryNames);
        Config cfg = loadConfig();
        List<Spec> estates = new ArrayList<>();
        for (Map<String, Object> raw : jdbc.queryForList(estateSelect())) {
            estates.add(specFrom(lower(raw), cities, districts, groups));
        }
        for (Src v : loadVaultSources(cities, districts, groups, "offer")) estates.add(v.spec);
        Map<String, java.util.Set<String>> reqDistricts = requestDistricts(districts);
        for (Map<String, Object> raw : requestRows) {
            Map<String, Object> r = lower(raw);
            Spec req = specFrom(r, cities, districts, groups);
            mergeDistricts(req, r, reqDistricts);
            int exact = 0, similar = 0;
            for (Spec es : estates) {
                Result res = VaultMatcher.score(es, req, cfg);
                if (res == null) continue;
                if ("exact".equals(res.grade)) exact++; else similar++;
            }
            out.put(String.valueOf(r.get("id")), new int[] {exact, similar});
        }
        return out;
    }

    /** What the matcher understood from a request row; shown when no estate matches so the cause is visible. */
    public Map<String, Object> specInfo(Map<String, Object> requestRow) {
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        Map<Long, String> categoryNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            categoryNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        Spec s = specFrom(lower(requestRow), cities, districts, categoryGroups(categoryNames));
        mergeDistricts(s, lower(requestRow), requestDistricts(districts));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("districts", s.districts.isEmpty() ? null : String.join("، ", s.districts));
        m.put("purpose", s.purpose == null ? null : ("sale".equals(s.purpose) ? "بيع" : "إيجار"));
        m.put("city", s.city);
        m.put("category", s.categoryId == null ? null : categoryNames.get(s.categoryId));
        List<String> missing = new ArrayList<>();
        if (s.categoryId == null) missing.add("نوع العقار");
        if (s.purpose == null) missing.add("الغرض (بيع/إيجار)");
        if (s.usage == null) missing.add("الاستخدام (سكني/تجاري)");
        if (s.city == null) missing.add("المدينة");
        if (s.districts.isEmpty()) missing.add("الحي");
        if (!((s.priceMin != null && s.priceMin > 0) || (s.priceMax != null && s.priceMax > 0))) missing.add("السعر");
        if (!((s.areaMin != null && s.areaMin > 0) || (s.areaMax != null && s.areaMax > 0))) missing.add("المساحة");
        m.put("usage", usageLabel(s.usage));
        m.put("missing", String.join("، ", missing));
        m.put("ok", missing.isEmpty());
        return m;
    }

    // ------------------------------------------------------------------ settings

    public static final String[][] SETTING_KEYS = {
        {"similarMin", "أدنى نسبة تطابق لظهور المطابقة (%)", "65"},
        {"priceSpan", "فرق السعر الذي يصبح عنده توافق السعر 0% (%)", "50"},
        {"areaSpan", "فرق المساحة الذي يصبح عنده توافق المساحة 0% (%)", "50"}
    };

    public Map<String, String> settingsValues() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String[] k : SETTING_KEYS) m.put(k[0], k[2]);
        try {
            for (Map<String, Object> r : jdbc.queryForList("select k, v from vault_match_settings")) {
                String key = String.valueOf(r.get("k"));
                if (m.containsKey(key) && r.get("v") != null) m.put(key, r.get("v").toString());
            }
        } catch (RuntimeException ignored) {
            // table missing: defaults
        }
        return m;
    }

    public Config loadConfig() {
        Map<String, String> m = settingsValues();
        Config c = new Config();
        // الأوزان ثابتة حسب وثيقة المعايير: السعر 50% والمساحة 50%، والإلزامية بتطابق كامل
        c.wCategory = 0; c.wDistrict = 0; c.wUsage = 0;
        c.wPrice = 50; c.wArea = 50;
        c.wRooms = 10;      // ثابت، لم يعد إعدادًا
        c.exactMin = 100;   // «مطابق» = 100% على كل المعايير
        c.similarMin = intOf(m.get("similarMin"), 65);
        c.priceTol = intOf(m.get("priceSpan"), 50);
        c.areaTol = intOf(m.get("areaSpan"), 50);
        c.priceFloor = 70;  // ثابت
        c.areaFloor = 70;   // ثابت
        return c;
    }

    private static int intOf(String s, int d) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return d;
        }
    }

    /** Returns null when saved, otherwise an error message. */
    public String saveSettings(Map<String, String> in) {
        Map<String, Integer> v = new LinkedHashMap<>();
        for (String[] k : SETTING_KEYS) {
            String raw = in.get(k[0]);
            int n;
            try {
                n = Integer.parseInt(raw == null ? "" : raw.trim());
            } catch (NumberFormatException e) {
                return "قيمة غير صالحة: " + k[1];
            }
            if (n < 0 || n > 100) return "القيمة يجب أن تكون بين 0 و100: " + k[1];
            v.put(k[0], n);
        }
        if (v.get("priceSpan") < 1 || v.get("areaSpan") < 1) return "فرق السعر والمساحة يجب أن يكون 1 على الأقل";
        if (v.get("similarMin") >= 100) return "أدنى درجة لـ«شبيه» يجب أن تكون أقل من 100";
        try {
            jdbc.update("create table if not exists vault_match_settings (k varchar(40) not null primary key,"
                    + " v varchar(100) null) engine=InnoDB default charset=utf8mb4");
            for (Map.Entry<String, Integer> e : v.entrySet()) {
                jdbc.update("insert into vault_match_settings (k, v) values (?, ?) on duplicate key update v = values(v)",
                        e.getKey(), String.valueOf(e.getValue()));
            }
        } catch (RuntimeException e) {
            return "تعذر الحفظ: " + e.getMessage();
        }
        clearCaches();
        return null;
    }

    // ------------------------------------------------------------------ indicators

    /** For the home widget and the inbox header. Never throws. */
    public Map<String, Long> homeCounts() {
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("fresh", 0L); m.put("exact", 0L); m.put("today", 0L); m.put("done", 0L);
        try {
            Config c = loadConfig();
            m.put("fresh", scalar("select count(*) from vault_matches where stale = 0 and status = 'new'"));
            m.put("exact", scalar("select count(*) from vault_matches where stale = 0 and status <> 'dismissed' and score >= ?", c.exactMin));
            m.put("today", scalar("select count(*) from vault_matches where stale = 0 and date(created_at) = curdate()"));
            m.put("done", scalar("select count(*) from vault_matches where status = 'done'"));
        } catch (RuntimeException ignored) {
            // table missing
        }
        return m;
    }

    private long scalar(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ diagnostics

    public Map<String, Object> diagnostics() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("estates", detect("estates", true));
        d.put("estate_requests", detect("estate_requests", false));
        return d;
    }

    private List<Map<String, String>> detect(String table, boolean single) {
        List<Map<String, String>> out = new ArrayList<>();
        List<Map<String, Object>> rows = jdbc.queryForList("select * from " + table + " limit 1");
        Map<String, Object> r = rows.isEmpty() ? new HashMap<>() : lower(rows.get(0));
        if (rows.isEmpty()) {
            for (Map<String, Object> c : jdbc.queryForList(
                    "select column_name as n from information_schema.columns where table_schema = database() and table_name = ?", table)) {
                r.put(String.valueOf(c.get("n")).toLowerCase(Locale.ROOT), "");
            }
        }
        out.add(row("الغرض", pickKey(r, C_PURPOSE)));
        out.add(row("التصنيف", pickKey(r, C_CATEGORY)));
        out.add(row("المدينة", pickKey(r, C_CITY)));
        out.add(row("الحي", pickKey(r, C_DISTRICT)));
        out.add(row("المساحة (واحدة)", pickKey(r, C_AREA)));
        out.add(row("المساحة من", pickKey(r, C_AREA_MIN)));
        out.add(row("المساحة إلى", pickKey(r, C_AREA_MAX)));
        out.add(row("السعر (واحد)", pickKey(r, C_PRICE)));
        out.add(row("السعر من", pickKey(r, C_PRICE_MIN)));
        out.add(row("السعر إلى", pickKey(r, C_PRICE_MAX)));
        out.add(row("المستخدم", pickKey(r, C_USER)));
        Map<String, String> all = new LinkedHashMap<>();
        all.put("field", "كل الأعمدة");
        all.put("column", String.join(", ", r.keySet()));
        out.add(all);
        return out;
    }

    private static Map<String, String> row(String field, String col) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("field", field);
        m.put("column", col == null ? "— غير موجود —" : col);
        return m;
    }

    // ------------------------------------------------------------------ hide (delete) and edit from the matches list

    private static final Map<String, String> TYPE_LABELS = new LinkedHashMap<>();
    static {
        TYPE_LABELS.put("estate", "عقار منشور");
        TYPE_LABELS.put("estate_request", "طلب في التطبيق");
        TYPE_LABELS.put("wa_offer", "واتساب · عرض");
        TYPE_LABELS.put("wa_request", "واتساب · طلب");
        TYPE_LABELS.put("vault_offer", "ذاكرة عقار · عرض");
        TYPE_LABELS.put("vault_request", "ذاكرة عقار · طلب");
    }
    private volatile boolean delReady;

    private void ensureDeleted() {
        if (delReady) return;
        jdbc.execute("create table if not exists match_deleted (src_type varchar(20) not null, src_id bigint not null,"
                + " note varchar(255) null, deleted_at datetime not null default current_timestamp,"
                + " primary key (src_type, src_id)) default charset=utf8mb4");
        delReady = true;
    }

    /** "type:id" of every item hidden from matching. */
    private java.util.Set<String> deletedKeys() {
        java.util.Set<String> s = new java.util.HashSet<>();
        try {
            ensureDeleted();
            for (Map<String, Object> r : jdbc.queryForList("select src_type, src_id from match_deleted")) {
                s.add(r.get("src_type") + ":" + r.get("src_id"));
            }
        } catch (RuntimeException ignored) { }
        return s;
    }

    public boolean hideItem(String type, long id, String note) {
        if (!TYPE_LABELS.containsKey(type)) return false;
        ensureDeleted();
        jdbc.update("insert into match_deleted (src_type, src_id, note) values (?,?,?)"
                + " on duplicate key update note = values(note), deleted_at = now()",
                type, id, note == null || note.isBlank() ? null : cut(note.trim(), 255));
        clearCaches();
        return true;
    }

    public boolean restoreItem(String type, long id) {
        ensureDeleted();
        int n = jdbc.update("delete from match_deleted where src_type = ? and src_id = ?", type, id);
        clearCaches();
        return n > 0;
    }

    /** Hidden items, newest first, each with the same info block the match cards use (when the source still exists). */
    public List<Map<String, Object>> deletedList() {
        List<Map<String, Object>> out = new ArrayList<>();
        WaCtx c = null;
        try { c = waContext(true); } catch (RuntimeException ignored) { }
        Map<String, Src> byKey = new HashMap<>();
        if (c != null) {
            List<List<Src>> all = new ArrayList<>();
            all.add(c.estates); all.add(c.requests); all.add(c.waOffers); all.add(c.waRequests);
            all.add(c.vaultOffers); all.add(c.vaultRequests);
            for (List<Src> l : all) for (Src x : l) byKey.put(x.type + ":" + x.id, x);
        }
        try {
            ensureDeleted();
            for (Map<String, Object> r : jdbc.queryForList(
                    "select src_type, src_id, note, deleted_at from match_deleted order by deleted_at desc")) {
                String type = String.valueOf(r.get("src_type"));
                long id = ((Number) r.get("src_id")).longValue();
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("type", type);
                o.put("id", id);
                o.put("typeLabel", TYPE_LABELS.getOrDefault(type, type));
                o.put("note", str(r.get("note")));
                o.put("at", dayOf(tsOf(r.get("deleted_at"))));
                Src x = byKey.get(type + ":" + id);
                o.put("info", x == null || c == null ? null
                        : srcInfo(x, c, type.endsWith("offer") || "estate".equals(type)));
                out.add(o);
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    private static String idStr(Object o) {
        if (o == null) return null;
        String s = o.toString().trim().replaceAll("\\.0+$", "");
        return s.isEmpty() ? null : s;
    }

    private static String numStr(Double v) {
        if (v == null) return "";
        return v == Math.rint(v) ? String.valueOf((long) v.doubleValue()) : String.valueOf(v);
    }

    /** Accepts Arabic-Indic digits and thousands separators; blank means empty; junk throws. */
    private static Double pn(String s, String label) {
        if (s == null) return null;
        StringBuilder b = new StringBuilder();
        for (char ch : s.toCharArray()) {
            if (ch >= '٠' && ch <= '٩') b.append((char) ('0' + (ch - '٠')));
            else if (ch >= '۰' && ch <= '۹') b.append((char) ('0' + (ch - '۰')));
            else if (ch == ',' || ch == '،' || Character.isWhitespace(ch)) continue;
            else if (ch == '٫') b.append('.');
            else b.append(ch);
        }
        String t = b.toString();
        if (t.isEmpty()) return null;
        try {
            double v = Double.parseDouble(t);
            if (v < 0 || Double.isNaN(v) || Double.isInfinite(v)) throw new NumberFormatException();
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("قيمة غير صالحة: " + label);
        }
    }

    private List<Map<String, Object>> optionList(String sql, Object... args) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(sql, args)) {
                if (r.get("id") == null || r.get("name") == null) continue;
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("id", idStr(r.get("id")));
                o.put("name", r.get("name").toString());
                out.add(o);
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    public List<Map<String, Object>> districtOptions(String cityId) {
        if (cityId == null || !numeric(cityId)) return new ArrayList<>();
        return optionList("select district_id as id, name_ar as name from districts_lite where city_id = ? order by name_ar",
                Long.valueOf(idStr(cityId)));
    }

    private String cityIdByName(String name, Map<String, String> cities) {
        String n = VaultMatcher.norm(name);
        if (n == null) return null;
        for (Map.Entry<String, String> e : cities.entrySet()) {
            if (n.equals(VaultMatcher.norm(e.getValue()))) return e.getKey();
        }
        return null;
    }

    /** Pivot table of an app request's districts: {requestColumn, districtColumn} or null. */
    private String[] pivotCols() {
        try {
            String reqCol = null, distCol = null;
            for (Map<String, Object> c : jdbc.queryForList(
                    "select column_name as n from information_schema.columns where table_schema = database()"
                  + " and table_name = 'estate_request_district'")) {
                String n = String.valueOf(c.get("n"));
                String l = n.toLowerCase(Locale.ROOT);
                if (l.contains("request") && reqCol == null) reqCol = n;
                else if (l.contains("district") && distCol == null) distCol = n;
            }
            return reqCol == null || distCol == null ? null : new String[] {reqCol, distCol};
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<String> requestDistrictIds(long id) {
        List<String> out = new ArrayList<>();
        String[] p = pivotCols();
        if (p == null) return out;
        try {
            for (Map<String, Object> r : jdbc.queryForList(
                    "select `" + p[1] + "` as d from estate_request_district where `" + p[0] + "` = ?", id)) {
                String d = idStr(r.get("d"));
                if (d != null) out.add(d);
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    /** Actual column names of estate_requests for each logical field (only those that exist). */
    private Map<String, String> requestColumns() {
        Map<String, String> have = new HashMap<>();
        try {
            for (Map<String, Object> c : jdbc.queryForList(
                    "select column_name as n from information_schema.columns where table_schema = database()"
                  + " and table_name = 'estate_requests'")) {
                String n = String.valueOf(c.get("n"));
                have.put(n.toLowerCase(Locale.ROOT), n);
            }
        } catch (RuntimeException ignored) { }
        Map<String, String> m = new LinkedHashMap<>();
        String[][] want = {
            {"purpose", "advertisement_type", "advertisementtype", "purpose", "request_type"},
            {"category", "category_id", "categoryid"},
            {"city", "city_id", "city", "city_name"},
            {"usage", "usage_type", "usage", "property_usage", "use_type"},
            {"areaMin", "area_min", "area_from", "min_area"},
            {"areaMax", "area_max", "area_to", "max_area"},
            {"area", "area", "space", "size", "land_area"},
            {"priceMin", "price_min", "price_from", "min_price", "budget_min"},
            {"priceMax", "price_max", "price_to", "max_price", "budget_max"},
            {"price", "price", "total_price"},
            {"notes", "notes", "note", "description", "details", "comment"}
        };
        for (String[] w : want) {
            for (int i = 1; i < w.length; i++) {
                if (have.containsKey(w[i])) { m.put(w[0], have.get(w[i])); break; }
            }
        }
        if (have.containsKey("updated_at")) m.put("updatedAt", have.get("updated_at"));
        return m;
    }

    /** The value the database already uses for a normalised choice (e.g. how "sale" is written), or the fallback. */
    private String vocab(String table, String col, java.util.function.Function<String, String> norm, String target, String fallback) {
        try {
            for (Map<String, Object> r : jdbc.queryForList(
                    "select distinct `" + col + "` as v from `" + table + "` where `" + col + "` is not null limit 200")) {
                String v = str(r.get("v"));
                if (v != null && target.equals(norm.apply(v))) return v;
            }
        } catch (RuntimeException ignored) { }
        return fallback;
    }

    private static String vaultUsage(String u) {
        return "res".equals(u) ? "residential" : "com".equals(u) ? "commercial" : "mixed".equals(u) ? "residential_commercial" : null;
    }

    private static String usageFallback(String u) {
        return vaultUsage(u);
    }

    /** Data for the edit form of one source item; null when it no longer exists. */
    public Map<String, Object> editModel(String type, long id) {
        if (!TYPE_LABELS.containsKey(type)) return null;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("type", type);
        d.put("id", id);
        d.put("typeLabel", TYPE_LABELS.get(type));
        if ("estate".equals(type)) {
            d.put("estateUrl", "/estates/" + id + "/edit");
            return d;
        }
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        Map<Long, String> catNames = new HashMap<>();
        for (Map.Entry<String, String> e : nameMap("select id as k, coalesce(name_ar, name) as v from categories").entrySet()) {
            catNames.put(Long.valueOf(e.getKey()), e.getValue());
        }
        Map<Long, String> groups = categoryGroups(catNames);
        Map<String, Object> r;
        Spec s;
        String cityId;
        List<String> tokens = new ArrayList<>();
        String notes;
        boolean hasNotes = true;
        switch (type) {
            case "vault_offer": case "vault_request": {
                List<Map<String, Object>> rows = jdbc.queryForList("select * from vault_items where id = ?", id);
                if (rows.isEmpty()) return null;
                r = lower(rows.get(0));
                s = vaultSpec(r, cities, districts, groups);
                cityId = idStr(r.get("city_id"));
                if (r.get("district_ids") != null) {
                    for (String t : r.get("district_ids").toString().split("[,،;|\\[\\]\"]+")) if (!t.trim().isEmpty()) tokens.add(t.trim());
                }
                notes = str(r.get("notes"));
                break;
            }
            case "wa_offer": case "wa_request": {
                List<Map<String, Object>> rows = jdbc.queryForList("select * from wa_records where id = ?", id);
                if (rows.isEmpty()) return null;
                r = lower(rows.get(0));
                s = waSpec(r, cities, groups);
                cityId = idStr(r.get("city_id"));
                if (cityId == null) cityId = cityIdByName(str(r.get("city_name")), cities);
                String dd = str(r.get("district"));
                if (dd != null) tokens.add(dd);
                String ex = str(r.get("extra_districts"));
                if (ex != null) for (String t : ex.split("[,،;|]+")) if (!t.trim().isEmpty()) tokens.add(t.trim());
                notes = str(r.get("notes"));
                break;
            }
            default: {
                List<Map<String, Object>> rows = jdbc.queryForList("select * from estate_requests where id = ?", id);
                if (rows.isEmpty()) return null;
                r = lower(rows.get(0));
                s = specFrom(r, cities, districts, groups);
                Object cv = pick(r, C_CITY);
                cityId = cv == null ? null : (numeric(cv.toString()) ? idStr(cv) : cityIdByName(cv.toString(), cities));
                tokens.addAll(requestDistrictIds(id));
                Map<String, String> rc = requestColumns();
                hasNotes = rc.containsKey("notes");
                notes = hasNotes ? str(r.get(rc.get("notes").toLowerCase(Locale.ROOT))) : null;
            }
        }
        List<Map<String, Object>> distOpts = districtOptions(cityId);
        Map<String, String> nameToId = new HashMap<>();
        for (Map<String, Object> o : distOpts) nameToId.put(VaultMatcher.norm(String.valueOf(o.get("name"))), String.valueOf(o.get("id")));
        java.util.Set<String> selected = new java.util.LinkedHashSet<>();
        List<String> unmatched = new ArrayList<>();
        for (String t : tokens) {
            if (numeric(t)) selected.add(idStr(t));
            else {
                String did = nameToId.get(VaultMatcher.norm(t));
                if (did != null) selected.add(did); else unmatched.add(t);
            }
        }
        d.put("purpose", s.purpose == null ? "" : s.purpose);
        d.put("usage", s.usage == null ? "" : s.usage);
        d.put("categoryId", s.categoryId == null ? "" : String.valueOf(s.categoryId));
        d.put("cityId", cityId == null ? "" : cityId);
        d.put("areaMin", numStr(s.areaMin));
        d.put("areaMax", numStr(s.areaMax));
        d.put("priceMin", numStr(s.priceMin));
        d.put("priceMax", numStr(s.priceMax));
        d.put("notes", notes == null ? "" : notes);
        d.put("hasNotes", hasNotes);
        d.put("selected", selected);
        d.put("unmatched", String.join("، ", unmatched));
        d.put("districts", distOpts);
        d.put("categories", optionList("select id as id, coalesce(name_ar, name) as name from categories order by 2"));
        d.put("cities", optionList("select city_id as id, name_ar as name from cities_lite order by name_ar"));
        return d;
    }

    private void ensureWaEditColumn() {
        try {
            Integer n = jdbc.queryForObject("select count(*) from information_schema.columns where table_schema = database()"
                    + " and table_name = 'wa_records' and column_name = 'local_edit'", Integer.class);
            if (n == null || n == 0) jdbc.execute("alter table wa_records add column local_edit tinyint(1) not null default 0");
        } catch (RuntimeException ignored) { }
    }

    /** Saves an admin edit to the source item. Returns null when saved, or an Arabic error message. */
    public String saveEdit(String type, long id, Map<String, String> f, List<String> districtIds) {
        if (!TYPE_LABELS.containsKey(type) || "estate".equals(type)) return "نوع غير مدعوم";
        String purposeV = blankToNull(f.get("purpose")), usageV = blankToNull(f.get("usage"));
        if (purposeV != null && !"sale".equals(purposeV) && !"rent".equals(purposeV)) return "الغرض غير صالح";
        if (usageV != null && !"res".equals(usageV) && !"com".equals(usageV) && !"mixed".equals(usageV)) return "الاستخدام غير صالح";
        String cat = blankToNull(f.get("category")), city = blankToNull(f.get("city"));
        if ((cat != null && !numeric(cat)) || (city != null && !numeric(city))) return "نوع العقار أو المدينة غير صالحة";
        Double aMin, aMax, pMin, pMax;
        try {
            aMin = pn(f.get("areaMin"), "المساحة من"); aMax = pn(f.get("areaMax"), "المساحة إلى");
            pMin = pn(f.get("priceMin"), "السعر من"); pMax = pn(f.get("priceMax"), "السعر إلى");
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        if (aMin != null && aMax != null && aMin > aMax) { Double t = aMin; aMin = aMax; aMax = t; }
        if (pMin != null && pMax != null && pMin > pMax) { Double t = pMin; pMin = pMax; pMax = t; }
        String notes = f.get("notes") == null ? null : cut(f.get("notes").trim(), 4000);
        if (notes != null && notes.isEmpty()) notes = null;
        List<String> dist = new ArrayList<>();
        if (districtIds != null) for (String x : districtIds) if (x != null && numeric(x.trim()) && dist.size() < 60) dist.add(idStr(x));
        Long catId = cat == null ? null : Long.valueOf(idStr(cat));
        Long cityId = city == null ? null : Long.valueOf(idStr(city));
        try {
            switch (type) {
                case "vault_offer": case "vault_request": return saveVault(id, purposeV, usageV, catId, cityId, dist, aMin, aMax, pMin, pMax, notes);
                case "wa_offer": case "wa_request": return saveWa(id, purposeV, usageV, catId, cityId, dist, aMin, aMax, pMin, pMax, notes);
                default: return saveAppRequest(id, purposeV, usageV, catId, cityId, dist, aMin, aMax, pMin, pMax, notes);
            }
        } finally {
            clearCaches();
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    private String saveVault(long id, String purpose, String usage, Long cat, Long city, List<String> dist,
                             Double aMin, Double aMax, Double pMin, Double pMax, String notes) {
        List<Map<String, Object>> cur = jdbc.queryForList("select district_ids from vault_items where id = ?", id);
        if (cur.isEmpty()) return "العنصر غير موجود";
        boolean quoted = cur.get(0).get("district_ids") != null && cur.get(0).get("district_ids").toString().contains("\"");
        StringBuilder js = new StringBuilder("[");
        for (int i = 0; i < dist.size(); i++) {
            if (i > 0) js.append(',');
            js.append(quoted ? "\"" + dist.get(i) + "\"" : dist.get(i));
        }
        js.append(']');
        Object region = null;
        if (city != null) {
            try {
                List<Map<String, Object>> rg = jdbc.queryForList("select region_id from cities_lite where city_id = ?", city);
                if (!rg.isEmpty()) region = rg.get(0).get("region_id");
            } catch (RuntimeException ignored) { }
        }
        jdbc.update("update vault_items set purpose = ?, usage_type = ?, category_id = ?, city_id = ?,"
                + " region_id = coalesce(?, region_id), district_ids = ?, area_min = ?, area_max = ?,"
                + " price_min = ?, price_max = ?, notes = ?, updated_at = now() where id = ?",
                purpose, vaultUsage(usage), cat, city, region, js.toString(), aMin, aMax, pMin, pMax, notes, id);
        return null;
    }

    private String saveWa(long id, String purpose, String usage, Long cat, Long city, List<String> dist,
                          Double aMin, Double aMax, Double pMin, Double pMax, String notes) {
        ensureWaEditColumn();
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        Map<String, String> districts = nameMap("select district_id as k, name_ar as v from districts_lite");
        String deal = purpose == null ? null : vocab("wa_records", "deal", VaultMatchService::purpose, purpose, purpose);
        String usageRaw = usage == null ? null : vocab("wa_records", "usage_type", VaultMatchService::usage, usage, usageFallback(usage));
        String cityName = city == null ? null : cities.get(String.valueOf(city));
        List<String> names = new ArrayList<>();
        for (String x : dist) if (districts.get(x) != null) names.add(districts.get(x));
        String first = names.isEmpty() ? null : names.get(0);
        String extra = names.size() > 1 ? String.join("، ", names.subList(1, names.size())) : null;
        List<String> missing = new ArrayList<>();
        if (deal == null) missing.add("الغرض");
        if (cat == null) missing.add("نوع العقار");
        if (city == null) missing.add("المدينة");
        if ((pMin == null || pMin <= 0) && (pMax == null || pMax <= 0)) missing.add("السعر");
        int n = jdbc.update("update wa_records set deal = ?, category_id = ?, usage_type = ?, city_id = ?, city_name = ?,"
                + " district = ?, extra_districts = ?, price = null, price_min = ?, price_max = ?, price_type = 'total',"
                + " area = null, area_min = ?, area_max = ?, notes = ?, is_complete = ?, missing_fields = ?,"
                + " local_edit = 1, updated_local = now() where id = ?",
                deal, cat, usageRaw, city == null ? null : (Object) city.intValue(), cityName, first, extra,
                pMin, pMax, aMin, aMax, notes, missing.isEmpty() ? 1 : 0,
                missing.isEmpty() ? null : String.join("، ", missing), id);
        return n > 0 ? null : "العنصر غير موجود";
    }

    private String saveAppRequest(long id, String purpose, String usage, Long cat, Long city, List<String> dist,
                                  Double aMin, Double aMax, Double pMin, Double pMax, String notes) {
        if (jdbc.queryForList("select id from estate_requests where id = ?", id).isEmpty()) return "العنصر غير موجود";
        Map<String, String> rc = requestColumns();
        StringBuilder set = new StringBuilder();
        List<Object> args = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Map<String, String> cities = nameMap("select city_id as k, name_ar as v from cities_lite");
        // purpose and usage are written the way the table already writes them
        if (rc.containsKey("purpose")) {
            String v = purpose == null ? null : vocab("estate_requests", rc.get("purpose"), VaultMatchService::purpose, purpose,
                    vocab("estates", "advertisement_type", VaultMatchService::purpose, purpose, purpose));
            addSet(set, args, rc.get("purpose"), v);
        } else if (purpose != null) skipped.add("الغرض");
        if (rc.containsKey("usage")) {
            String v = usage == null ? null : vocab("estate_requests", rc.get("usage"), VaultMatchService::usage, usage, usageFallback(usage));
            addSet(set, args, rc.get("usage"), v);
        } else if (usage != null) skipped.add("الاستخدام");
        if (rc.containsKey("category")) addSet(set, args, rc.get("category"), cat);
        else if (cat != null) skipped.add("نوع العقار");
        if (rc.containsKey("city")) {
            String col = rc.get("city");
            boolean byId = col.toLowerCase(Locale.ROOT).contains("id");
            addSet(set, args, col, city == null ? null : (byId ? (Object) city : cities.get(String.valueOf(city))));
        } else if (city != null) skipped.add("المدينة");
        if (rc.containsKey("areaMin") && rc.containsKey("areaMax")) {
            addSet(set, args, rc.get("areaMin"), aMin);
            addSet(set, args, rc.get("areaMax"), aMax);
            if (rc.containsKey("area")) addSet(set, args, rc.get("area"), null);
        } else if (rc.containsKey("area")) {
            addSet(set, args, rc.get("area"), aMax != null ? aMax : aMin);
        } else if (aMin != null || aMax != null) skipped.add("المساحة");
        if (rc.containsKey("priceMin") && rc.containsKey("priceMax")) {
            addSet(set, args, rc.get("priceMin"), pMin);
            addSet(set, args, rc.get("priceMax"), pMax);
            if (rc.containsKey("price")) addSet(set, args, rc.get("price"), null);
        } else if (rc.containsKey("price")) {
            addSet(set, args, rc.get("price"), pMax != null ? pMax : pMin);
        } else if (pMin != null || pMax != null) skipped.add("السعر");
        if (rc.containsKey("notes")) addSet(set, args, rc.get("notes"), notes);
        if (rc.containsKey("updatedAt")) set.append(set.length() > 0 ? ", " : "").append('`').append(rc.get("updatedAt")).append("` = now()");
        if (set.length() > 0) {
            args.add(id);
            jdbc.update("update estate_requests set " + set + " where id = ?", args.toArray());
        }
        String[] p = pivotCols();
        if (p != null) {
            List<String> before = requestDistrictIds(id);
            try {
                jdbc.update("delete from estate_request_district where `" + p[0] + "` = ?", id);
                for (String x : dist) {
                    jdbc.update("insert into estate_request_district (`" + p[0] + "`, `" + p[1] + "`) values (?, ?)", id, Long.valueOf(x));
                }
            } catch (RuntimeException e) {
                try {
                    jdbc.update("delete from estate_request_district where `" + p[0] + "` = ?", id);
                    for (String x : before) {
                        jdbc.update("insert into estate_request_district (`" + p[0] + "`, `" + p[1] + "`) values (?, ?)", id, Long.valueOf(x));
                    }
                } catch (RuntimeException ignored) { }
                return "تعذر حفظ الأحياء: " + cut(String.valueOf(e.getMessage()), 160);
            }
        } else if (!dist.isEmpty()) skipped.add("الأحياء");
        return skipped.isEmpty() ? null : "تم الحفظ، لكن لم تُحفظ هذه الحقول (لا يوجد عمود لها في جدول الطلبات): " + String.join("، ", skipped);
    }

    private static void addSet(StringBuilder set, List<Object> args, String col, Object v) {
        if (set.length() > 0) set.append(", ");
        set.append('`').append(col).append("` = ?");
        args.add(v);
    }
}
