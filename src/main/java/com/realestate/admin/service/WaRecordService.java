package com.realestate.admin.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WhatsApp chatbot records (offers and requests). They are mirrored into the local table wa_records,
 * either by the scheduled sync (wa.api.url) or by a manual JSON import. Admin follow-up fields
 * (status, note, follow-up date) live in the same table and are never overwritten by a sync.
 */
@Service
public class WaRecordService {

    private static final Logger log = LoggerFactory.getLogger(WaRecordService.class);
    private static final ZoneId RIYADH = ZoneId.of("Asia/Riyadh");

    public static final Map<String, String> ADMIN_STATUS = new LinkedHashMap<>();
    static {
        ADMIN_STATUS.put("new", "جديد");
        ADMIN_STATUS.put("contacted", "تم التواصل");
        ADMIN_STATUS.put("progress", "قيد المتابعة");
        ADMIN_STATUS.put("done", "منتهي");
        ADMIN_STATUS.put("dismissed", "مستبعد");
    }

    private static final Map<String, String> PROPERTY_LABELS = new LinkedHashMap<>();
    private static final Map<String, String> ROLE_LABELS = new LinkedHashMap<>();
    static {
        String[][] p = {
            {"apartment", "شقة"}, {"villa", "فيلا"}, {"land", "أرض"}, {"building", "عمارة"}, {"station", "محطة"},
            {"floor", "دور"}, {"duplex", "دوبلكس"}, {"townhouse", "تاون هاوس"}, {"farm", "مزرعة"}, {"shop", "محل"},
            {"store", "محل"}, {"office", "مكتب"}, {"warehouse", "مستودع"}, {"rest_house", "استراحة"}, {"chalet", "شاليه"},
            {"hotel", "فندق"}, {"showroom", "معرض"}, {"tower", "برج"}, {"compound", "مجمع"}, {"palace", "قصر"},
            {"room", "غرفة"}, {"studio", "استوديو"}, {"commercial", "تجاري"}, {"residential", "سكني"}, {"other", "أخرى"}
        };
        for (String[] x : p) PROPERTY_LABELS.put(x[0], x[1]);
        String[][] r = {
            {"owner", "مالك"}, {"broker", "وسيط"}, {"agent", "وسيط"}, {"tenant", "مستأجر"}, {"buyer", "مشتري"},
            {"seller", "بائع"}, {"landlord", "مؤجر"}, {"office", "مكتب عقاري"}
        };
        for (String[] x : r) ROLE_LABELS.put(x[0], x[1]);
    }

    /** Arabic label of a property type code coming from the bot; unknown codes are shown as they are. */
    public static String propertyLabel(String code) {
        if (code == null || code.isBlank()) return null;
        String k = code.trim().toLowerCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
        return PROPERTY_LABELS.getOrDefault(k, code.trim());
    }

    private static String roleLabel(String code) {
        if (code == null || code.isBlank()) return null;
        return ROLE_LABELS.getOrDefault(code.trim().toLowerCase(Locale.ROOT), code.trim());
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String lastSync = "لم تتم مزامنة بعد";

    // TEMPORARY: default API URL (it carries the access key). Later move it to the server settings by setting
    // the WA_API_URL environment variable (it overrides this default), then delete the default below.
    @Value("${wa.api.url:https://api.aqarautomation.com/e/5ekToaNfOzsOHHlh9VMeaW4Z5TFpJaRTT2Es5_kBja4/records}")
    private String apiUrl;
    @Value("${wa.api.token:}")
    private String apiToken;
    @Value("${wa.api.auth-header:Authorization}")
    private String authHeader;
    @Value("${wa.api.auth-prefix:Bearer }")
    private String authPrefix;
    @Value("${wa.api.cursor-param:cursor}")
    private String cursorParam;

    public WaRecordService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ schema

    /** Spec columns that an admin edit in the matches list protects from being overwritten by the next sync. */
    private static final java.util.Set<String> LOCAL_GUARD = new java.util.HashSet<>(java.util.Arrays.asList(
            "deal", "category_id", "usage_type", "city_id", "city_name", "district", "extra_districts",
            "price", "price_min", "price_max", "price_type", "area", "area_min", "area_max", "notes",
            "is_complete", "missing_fields"));

    @PostConstruct
    public void ensureSchema() {
        try {
            jdbc.execute("create table if not exists wa_records ("
                + " id bigint not null primary key,"
                + " record_type varchar(20) null, deal varchar(20) null, property_type varchar(80) null,"
                + " category_id bigint null, usage_type varchar(20) null,"
                + " city_id int null, city_name varchar(120) null, district varchar(190) null, extra_districts text null,"
                + " price decimal(18,2) null, price_min decimal(18,2) null, price_max decimal(18,2) null, price_type varchar(20) null,"
                + " area decimal(18,2) null, area_min decimal(18,2) null, area_max decimal(18,2) null, rooms int null,"
                + " contact_id bigint null, contact_name varchar(190) null, contact_phone varchar(60) null, owner_role varchar(60) null,"
                + " notes text null, src_status varchar(30) null, is_complete tinyint(1) null, missing_fields varchar(255) null,"
                + " urgent tinyint(1) not null default 0, wants_viewing tinyint(1) not null default 0, importance int null,"
                + " source_url varchar(500) null, src_created datetime null, src_updated datetime null,"
                + " deleted tinyint(1) not null default 0, raw mediumtext null, synced_at datetime null,"
                + " admin_status varchar(20) not null default 'new', admin_note text null, follow_up_at date null, updated_local datetime null,"
                + " key idx_wa_deleted (deleted, record_type, deal), key idx_wa_created (src_created)"
                + ") engine=InnoDB default charset=utf8mb4 collate=utf8mb4_unicode_ci");
            Integer n = jdbc.queryForObject("select count(*) from information_schema.columns where table_schema = database()"
                + " and table_name = 'wa_records' and column_name = 'local_edit'", Integer.class);
            if (n == null || n == 0) jdbc.execute("alter table wa_records add column local_edit tinyint(1) not null default 0");
        } catch (RuntimeException e) {
            log.warn("wa_records schema check failed: {}", e.getMessage());
        }
    }

    public boolean apiConfigured() {
        return apiUrl != null && !apiUrl.isBlank();
    }

    public String lastSync() {
        return lastSync;
    }

    // ------------------------------------------------------------------ sync / import

    @Scheduled(initialDelay = 90_000, fixedDelay = 600_000)
    public void scheduled() {
        if (!apiConfigured()) return;
        sync();
    }

    public String sync() {
        if (!apiConfigured()) return "لم يُضبط رابط الواجهة (WA_API_URL)";
        if (!running.compareAndSet(false, true)) return "المزامنة تعمل الآن";
        String result;
        try {
            Timestamp start = new Timestamp(System.currentTimeMillis());
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            String cursor = null;
            int total = 0, pages = 0;
            boolean complete = true;
            while (true) {
                if (pages++ >= 100) { complete = false; break; }
                String url = apiUrl.trim();
                if (cursor != null) {
                    url += (url.contains("?") ? "&" : "?") + cursorParam + "=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
                }
                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                        .header("Accept", "application/json").GET();
                if (apiToken != null && !apiToken.isBlank()) rb.header(authHeader, authPrefix + apiToken.trim());
                HttpResponse<String> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() / 100 != 2) {
                    result = "فشلت المزامنة: استجابة " + resp.statusCode();
                    lastSync = stamp() + " · " + result;
                    return result;
                }
                JsonNode root = mapper.readTree(resp.body());
                total += upsertAll(root);
                String next = nextCursor(root);
                if (next == null || next.equals(cursor)) break;
                cursor = next;
            }
            if (complete && total > 0) {
                jdbc.update("update wa_records set deleted = 1 where deleted = 0 and (synced_at is null or synced_at < ?)", start);
            }
            result = "تمت المزامنة: " + total + " سجلًا";
        } catch (Exception e) {
            log.warn("wa sync failed: {}", e.getMessage());
            result = "فشلت المزامنة: تعذر الاتصال بالواجهة";
        } finally {
            running.set(false);
        }
        lastSync = stamp() + " · " + result;
        return result;
    }

    /** Manual import of a JSON payload: an array, or an object holding rows / data / records / items. */
    public String importJson(String json) {
        if (json == null || json.isBlank()) return "لا توجد بيانات للاستيراد";
        try {
            int n = upsertAll(mapper.readTree(json));
            lastSync = stamp() + " · استيراد يدوي: " + n + " سجلًا";
            return "تم استيراد " + n + " سجلًا";
        } catch (Exception e) {
            return "صيغة JSON غير صالحة";
        }
    }

    private static String stamp() {
        return java.time.LocalDateTime.now(RIYADH).toString().substring(0, 16).replace('T', ' ');
    }

    private static String nextCursor(JsonNode root) {
        if (root == null || !root.isObject()) return null;
        for (String k : new String[] {"next_cursor", "nextCursor"}) {
            JsonNode n = root.get(k);
            if (n != null && !n.isNull() && !n.asText().isBlank()) return n.asText();
        }
        return null;
    }

    private int upsertAll(JsonNode root) {
        JsonNode rows = root;
        if (root != null && root.isObject()) {
            rows = null;
            for (String k : new String[] {"rows", "data", "records", "items"}) {
                if (root.has(k) && root.get(k).isArray()) { rows = root.get(k); break; }
            }
        }
        int n = 0;
        if (rows == null || !rows.isArray()) return 0;
        for (JsonNode r : rows) {
            try {
                if (upsert(r)) n++;
            } catch (RuntimeException e) {
                log.warn("wa record skipped: {}", e.getMessage());
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ parsing helpers

    private static String text(JsonNode r, String k) {
        JsonNode n = r.get(k);
        if (n == null || n.isNull()) return null;
        String s = n.asText();
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static Double dec(JsonNode r, String... keys) {
        for (String k : keys) {
            JsonNode n = r.get(k);
            if (n == null || n.isNull()) continue;
            try {
                double d = n.isNumber() ? n.asDouble() : Double.parseDouble(n.asText().replace(",", "").trim());
                if (d > 0) return d;
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    private static Long lng(JsonNode r, String k) {
        Double d = dec(r, k);
        return d == null ? null : d.longValue();
    }

    private static boolean bool(JsonNode r, String k) {
        JsonNode n = r.get(k);
        return n != null && !n.isNull() && (n.isBoolean() ? n.asBoolean() : "true".equalsIgnoreCase(n.asText()) || "1".equals(n.asText()));
    }

    private static Timestamp ts(JsonNode r, String k) {
        String s = text(r, k);
        if (s == null) return null;
        try {
            return Timestamp.valueOf(OffsetDateTime.parse(s).atZoneSameInstant(RIYADH).toLocalDateTime());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String list(JsonNode r, String k) {
        JsonNode n = r.get(k);
        if (n == null || n.isNull()) return null;
        if (n.isArray()) {
            List<String> out = new ArrayList<>();
            for (JsonNode x : n) if (x.asText() != null && !x.asText().isBlank()) out.add(x.asText().trim());
            return out.isEmpty() ? null : String.join("، ", out);
        }
        String s = n.asText();
        return s == null || s.isBlank() ? null : s.trim();
    }

    private boolean upsert(JsonNode r) {
        Long id = lng(r, "id");
        if (id == null) return false;
        String deal = text(r, "deal");
        String ptype = text(r, "property_type");
        Long cityId = lng(r, "city_id");
        String cityName = text(r, "city_name");
        Double price = dec(r, "price"), pMin = dec(r, "price_min"), pMax = dec(r, "price_max");

        List<String> missing = new ArrayList<>();
        if (deal == null) missing.add("الغرض");
        if (ptype == null) missing.add("نوع العقار");
        if (cityId == null && cityName == null) missing.add("المدينة");
        if (price == null && pMin == null && pMax == null) missing.add("السعر");
        String missingText = r.has("missing_fields") && !r.get("missing_fields").isNull() ? list(r, "missing_fields")
                : (missing.isEmpty() ? null : String.join("، ", missing));
        boolean complete = r.has("is_complete") && !r.get("is_complete").isNull() ? bool(r, "is_complete") : missing.isEmpty();

        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", id);
        v.put("record_type", text(r, "record_type"));
        v.put("deal", deal);
        v.put("property_type", ptype);
        v.put("category_id", lng(r, "category_id"));
        v.put("usage_type", text(r, "usage"));
        v.put("city_id", cityId == null ? null : cityId.intValue());
        v.put("city_name", cityName);
        v.put("district", text(r, "district"));
        v.put("extra_districts", list(r, "extra_districts"));
        v.put("price", price);
        v.put("price_min", pMin);
        v.put("price_max", pMax);
        v.put("price_type", text(r, "price_type"));
        v.put("area", dec(r, "area_m2", "area"));
        v.put("area_min", dec(r, "area_min"));
        v.put("area_max", dec(r, "area_max"));
        Long rooms = lng(r, "rooms");
        v.put("rooms", rooms == null ? null : rooms.intValue());
        v.put("contact_id", lng(r, "contact_id"));
        v.put("contact_name", text(r, "contact_name"));
        v.put("contact_phone", text(r, "contact_phone"));
        v.put("owner_role", text(r, "owner_role"));
        v.put("notes", text(r, "notes"));
        v.put("src_status", text(r, "status"));
        v.put("is_complete", complete ? 1 : 0);
        v.put("missing_fields", missingText);
        v.put("urgent", bool(r, "urgent") ? 1 : 0);
        v.put("wants_viewing", bool(r, "wants_viewing") ? 1 : 0);
        Long imp = lng(r, "importance");
        v.put("importance", imp == null ? null : imp.intValue());
        v.put("source_url", text(r, "source_url"));
        v.put("src_created", ts(r, "created_at"));
        v.put("src_updated", ts(r, "updated_at"));
        boolean closed = text(r, "deleted_at") != null || "closed".equalsIgnoreCase(text(r, "status")) || "deleted".equalsIgnoreCase(text(r, "status"));
        v.put("deleted", closed ? 1 : 0);
        v.put("raw", r.toString());
        v.put("synced_at", new Timestamp(System.currentTimeMillis()));

        StringBuilder cols = new StringBuilder(), ph = new StringBuilder(), upd = new StringBuilder();
        for (String c : v.keySet()) {
            if (cols.length() > 0) { cols.append(','); ph.append(','); }
            cols.append(c); ph.append('?');
            if (!c.equals("id")) {
                if (upd.length() > 0) upd.append(',');
                if (LOCAL_GUARD.contains(c)) upd.append(c).append("=if(local_edit=1,").append(c).append(",values(").append(c).append("))");
                else upd.append(c).append("=values(").append(c).append(')');
            }
        }
        jdbc.update("insert into wa_records (" + cols + ") values (" + ph + ") on duplicate key update " + upd, v.values().toArray());
        return true;
    }

    // ------------------------------------------------------------------ queries

    private static boolean truthy(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        return "1".equals(o.toString()) || "true".equalsIgnoreCase(o.toString());
    }

    private static String s(Object o) {
        return o == null ? null : o.toString();
    }

    private static String fmt(Object o) {
        if (!(o instanceof Number)) return null;
        double d = ((Number) o).doubleValue();
        if (d <= 0) return null;
        return new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US)).format(d);
    }

    private static String range(Object a, Object b, String unit) {
        String x = fmt(a), y = fmt(b);
        if (x == null && y == null) return null;
        if (x != null && y != null && !x.equals(y)) return x + " – " + y + unit;
        return (x != null ? x : y) + unit;
    }

    private static String day(Object o) {
        if (o == null) return null;
        String t = o.toString();
        return t.length() >= 10 ? t.substring(0, 10) : t;
    }

    private Map<String, Object> decorate(Map<String, Object> m) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", m.get("id"));
        String type = s(m.get("record_type"));
        o.put("type", type);
        o.put("typeLabel", "request".equals(type) ? "طلب" : ("offer".equals(type) ? "عرض" : "—"));
        String deal = s(m.get("deal"));
        o.put("deal", deal);
        o.put("dealLabel", "sale".equals(deal) ? "بيع" : ("rent".equals(deal) ? "إيجار" : "—"));
        o.put("propertyType", propertyLabel(s(m.get("property_type"))) == null ? "—" : propertyLabel(s(m.get("property_type"))));
        String usage = s(m.get("usage_type"));
        o.put("usage", usage == null ? null : ("residential".equals(usage) ? "سكني" : ("commercial".equals(usage) ? "تجاري" : "مختلط")));
        String city = s(m.get("city_name")) != null ? s(m.get("city_name")) : (m.get("city_id") == null ? null : "مدينة #" + m.get("city_id"));
        o.put("city", city == null ? "—" : city);
        o.put("district", s(m.get("district")));
        o.put("extraDistricts", s(m.get("extra_districts")));
        String unit = "per_m2".equals(s(m.get("price_type"))) ? " ر.س/م²" : ("per_year".equals(s(m.get("price_type"))) ? " ر.س/سنة" : " ر.س");
        String price = fmt(m.get("price")) != null ? fmt(m.get("price")) + unit : range(m.get("price_min"), m.get("price_max"), unit);
        o.put("price", price == null ? "—" : price);
        String area = fmt(m.get("area")) != null ? fmt(m.get("area")) + " م²" : range(m.get("area_min"), m.get("area_max"), " م²");
        o.put("area", area == null ? "—" : area);
        o.put("rooms", m.get("rooms"));
        String name = s(m.get("contact_name"));
        String phone = s(m.get("contact_phone"));
        o.put("name", name == null ? (m.get("contact_id") == null ? "—" : "جهة اتصال #" + m.get("contact_id")) : name);
        o.put("phone", phone);
        o.put("wa", Phones.wa(phone));
        o.put("tel", Phones.tel(phone));
        o.put("ownerRole", roleLabel(s(m.get("owner_role"))));
        o.put("notes", s(m.get("notes")));
        o.put("srcStatus", s(m.get("src_status")));
        boolean complete = truthy(m.get("is_complete"));
        o.put("complete", complete);
        o.put("missing", s(m.get("missing_fields")));
        o.put("urgent", truthy(m.get("urgent")));
        o.put("wantsViewing", truthy(m.get("wants_viewing")));
        o.put("importance", m.get("importance"));
        o.put("sourceUrl", s(m.get("source_url")));
        o.put("created", day(m.get("src_created")));
        o.put("updated", s(m.get("src_updated")));
        o.put("deleted", truthy(m.get("deleted")));
        String as = s(m.get("admin_status")) == null ? "new" : s(m.get("admin_status"));
        o.put("adminStatus", as);
        o.put("adminLabel", ADMIN_STATUS.getOrDefault(as, as));
        o.put("adminNote", s(m.get("admin_note")));
        o.put("followUp", day(m.get("follow_up_at")));
        return o;
    }

    public Map<String, Object> search(Map<String, String> f, int page, int size, java.util.Set<Long> onlyIds) {
        StringBuilder w = new StringBuilder(" where 1=1");
        List<Object> a = new ArrayList<>();
        if (!"1".equals(f.get("deleted"))) w.append(" and deleted = 0");
        if (onlyIds != null) {
            if (onlyIds.isEmpty()) {
                w.append(" and 1 = 0");
            } else {
                StringBuilder in = new StringBuilder();
                for (Long id : onlyIds) { in.append(in.length() == 0 ? "?" : ",?"); a.add(id); }
                w.append(" and id in (").append(in).append(")");
            }
        }
        String q = clean(f.get("q"));
        if (q != null) {
            String like = "%" + q + "%";
            w.append(" and (notes like ? or district like ? or city_name like ? or contact_name like ? or contact_phone like ? or property_type like ? or cast(id as char) = ?)");
            for (int i = 0; i < 6; i++) a.add(like);
            a.add(q);
        }
        eq(w, a, "record_type", f.get("type"), "offer", "request");
        eq(w, a, "deal", f.get("deal"), "sale", "rent");
        String as = f.get("adminStatus");
        if (as != null && ADMIN_STATUS.containsKey(as)) { w.append(" and admin_status = ?"); a.add(as); }
        if ("yes".equals(f.get("complete"))) w.append(" and is_complete = 1");
        if ("no".equals(f.get("complete"))) w.append(" and (is_complete = 0 or is_complete is null)");
        if ("1".equals(f.get("urgent"))) w.append(" and urgent = 1");
        String pt = clean(f.get("propertyType"));
        if (pt != null) { w.append(" and property_type = ?"); a.add(pt); }
        String city = clean(f.get("city"));
        if (city != null) { w.append(" and coalesce(city_name, concat('مدينة #', city_id)) = ?"); a.add(city); }
        String c = f.get("created");
        if ("today".equals(c)) w.append(" and date(src_created) = curdate()");
        else if ("yesterday".equals(c)) w.append(" and date(src_created) = date_sub(curdate(), interval 1 day)");
        else if ("week".equals(c)) w.append(" and src_created >= date_sub(curdate(), interval 6 day)");
        else if ("month".equals(c)) w.append(" and date_format(src_created, '%Y-%m') = date_format(curdate(), '%Y-%m')");
        else if ("30".equals(c)) w.append(" and src_created >= date_sub(curdate(), interval 29 day)");
        else if ("90".equals(c)) w.append(" and src_created >= date_sub(curdate(), interval 89 day)");
        date(w, a, " and date(src_created) >= ?", f.get("from"));
        date(w, a, " and date(src_created) <= ?", f.get("to"));
        if ("due".equals(f.get("follow"))) w.append(" and follow_up_at is not null and follow_up_at <= curdate() and admin_status not in ('done','dismissed')");

        String sort = f.get("sort");
        String order = "old".equals(sort) ? " order by coalesce(src_created, synced_at) asc, id asc"
                : ("urgent".equals(sort) ? " order by urgent desc, importance desc, coalesce(src_created, synced_at) desc"
                : " order by coalesce(src_created, synced_at) desc, id desc");

        Long total = jdbc.queryForObject("select count(*) from wa_records" + w, Long.class, a.toArray());
        long t = total == null ? 0 : total;
        int pageSize = Math.max(1, size);
        int pages = (int) Math.max(1, (t + pageSize - 1) / pageSize);
        int p = Math.min(Math.max(0, page), pages - 1);
        List<Object> pa = new ArrayList<>(a);
        pa.add(pageSize);
        pa.add(p * pageSize);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> m : jdbc.queryForList("select * from wa_records" + w + order + " limit ? offset ?", pa.toArray())) {
            rows.add(decorate(m));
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

    private static String clean(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    private static void eq(StringBuilder w, List<Object> a, String col, String v, String... allowed) {
        if (v == null) return;
        for (String x : allowed) if (x.equals(v)) { w.append(" and ").append(col).append(" = ?"); a.add(v); return; }
    }

    private static void date(StringBuilder w, List<Object> a, String clause, String v) {
        if (v != null && v.matches("\\d{4}-\\d{2}-\\d{2}")) { w.append(clause); a.add(v); }
    }

    private long count(String sql) {
        try {
            Long n = jdbc.queryForObject(sql, Long.class);
            return n == null ? 0 : n;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    public Map<String, Object> counters() {
        Map<String, Object> k = new LinkedHashMap<>();
        k.put("total", count("select count(*) from wa_records where deleted = 0"));
        k.put("requests", count("select count(*) from wa_records where deleted = 0 and record_type = 'request'"));
        k.put("offers", count("select count(*) from wa_records where deleted = 0 and record_type = 'offer'"));
        k.put("incomplete", count("select count(*) from wa_records where deleted = 0 and (is_complete = 0 or is_complete is null)"));
        k.put("fresh", count("select count(*) from wa_records where deleted = 0 and admin_status = 'new'"));
        k.put("urgent", count("select count(*) from wa_records where deleted = 0 and urgent = 1 and admin_status not in ('done','dismissed')"));
        k.put("due", count("select count(*) from wa_records where deleted = 0 and follow_up_at is not null and follow_up_at <= curdate() and admin_status not in ('done','dismissed')"));
        return k;
    }

    public Map<String, Object> options() {
        Map<String, Object> o = new LinkedHashMap<>();
        List<Map<String, String>> types = new ArrayList<>();
        List<String> cities = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList("select distinct property_type as v from wa_records where property_type is not null and deleted = 0 order by 1")) {
                Map<String, String> t = new LinkedHashMap<>();
                t.put("value", s(r.get("v")));
                t.put("label", propertyLabel(s(r.get("v"))));
                types.add(t);
            }
            for (Map<String, Object> r : jdbc.queryForList("select distinct coalesce(city_name, concat('مدينة #', city_id)) as v from wa_records where (city_name is not null or city_id is not null) and deleted = 0 order by 1")) cities.add(s(r.get("v")));
        } catch (RuntimeException ignored) { }
        o.put("propertyTypes", types);
        o.put("cities", cities);
        o.put("adminStatuses", ADMIN_STATUS);
        return o;
    }

    public Map<String, Object> detail(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from wa_records where id = ?", id);
        if (rows.isEmpty()) return null;
        Map<String, Object> m = rows.get(0);
        Map<String, Object> d = decorate(m);
        String who = "request".equals(d.get("type")) ? "طلبك" : "عرضك";
        String msg = "مرحبًا" + ("—".equals(d.get("name")) || String.valueOf(d.get("name")).startsWith("جهة") ? "" : " " + d.get("name"))
                + "، نتواصل معك بخصوص " + who + " (" + d.get("dealLabel") + " " + d.get("propertyType") + " في " + d.get("city") + ")."
                + " هل ما زال متاحًا؟";
        d.put("waLink", Phones.waLink((String) d.get("phone"), msg));
        List<Map<String, String>> all = new ArrayList<>();
        try {
            JsonNode raw = mapper.readTree(s(m.get("raw")));
            Map<String, JsonNode> sorted = new TreeMap<>();
            for (Iterator<Map.Entry<String, JsonNode>> it = raw.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                sorted.put(e.getKey(), e.getValue());
            }
            for (Map.Entry<String, JsonNode> e : sorted.entrySet()) {
                if (e.getValue().isNull() || e.getValue().asText().isBlank() || "[]".equals(e.getValue().toString())) continue;
                Map<String, String> kv = new LinkedHashMap<>();
                kv.put("k", e.getKey());
                kv.put("v", e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString());
                all.add(kv);
            }
        } catch (Exception ignored) { }
        d.put("all", all);
        d.put("statuses", ADMIN_STATUS);
        return d;
    }

    // ------------------------------------------------------------------ admin actions

    public boolean updateAdmin(long id, String status, String note, String followUp) {
        if (status == null || !ADMIN_STATUS.containsKey(status)) return false;
        LocalDate fu = null;
        if (followUp != null && !followUp.isBlank()) {
            try {
                fu = LocalDate.parse(followUp.trim());
            } catch (RuntimeException e) {
                return false;
            }
        }
        String n = note == null || note.isBlank() ? null : note.trim();
        return jdbc.update("update wa_records set admin_status = ?, admin_note = ?, follow_up_at = ?, updated_local = now() where id = ?",
                status, n, fu == null ? null : java.sql.Date.valueOf(fu), id) > 0;
    }
}
