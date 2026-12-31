package com.realestate.admin.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure scoring logic for the smart match feature (no Spring, no database).
 * Follows the product spec: purpose and city are essential, then weighted criteria out of 100.
 * A criterion the request left empty takes its full weight.
 */
public final class VaultMatcher {

    private VaultMatcher() { }

    public static final class Config {
        public int wCategory = 30, wDistrict = 25, wPrice = 25, wArea = 15, wUsage = 5, wRooms = 10;
        public int exactMin = 85, similarMin = 65;
        public int priceTol = 15, areaTol = 15;   // percent
        /** When a request names a single number (a ceiling), offers below this % of it lose points. 0 turns it off. */
        public int priceFloor = 70, areaFloor = 70;
    }

    /** Normalized description of a property (offer) or a request. Null means unknown. */
    public static final class Spec {
        public String purpose;                 // "sale" | "rent"
        public Long categoryId;
        public String categoryGroup;           // close categories share a group
        public String city;                    // normalized name
        public Set<String> districts = new HashSet<>();
        public Double areaMin, areaMax, priceMin, priceMax;
        public String usage;                   // "res" | "com" | "mixed"
        public Long userId;
        public Integer rooms;                  // bedrooms, when known
    }

    /** One weighted criterion in the breakdown shown on the match details page. */
    public static final class Part {
        public final String label;
        public final double got;
        public final int max;
        public final String level;             // "full" | "half" | "zero"
        public final String note;
        Part(String label, double got, int max, String note) {
            this.label = label; this.got = got; this.max = max; this.note = note;
            this.level = got >= max ? "full" : (got > 0 ? "half" : "zero");
        }
        public long gotRounded() { return Math.round(got); }
        public int percent() { return max == 0 ? 0 : (int) Math.round(got * 100.0 / max); }
    }

    public static final class Result {
        public final int score;
        public final String grade;             // "exact" | "similar"
        public final List<String> reasons;
        public final List<Part> parts;
        Result(int score, String grade, List<String> reasons, List<Part> parts) {
            this.score = score; this.grade = grade; this.reasons = reasons; this.parts = parts;
        }
    }

    /** Returns null when the pair is not a match (essential mismatch or below the similar threshold). */
    public static Result score(Spec offer, Spec request, Config c) {
        if (offer.userId != null && offer.userId.equals(request.userId)) return null;
        // a request that left the purpose empty can meet any offer, but never as an exact match
        boolean purposeOpen = request.purpose == null && offer.purpose != null;
        if (!purposeOpen && (offer.purpose == null || request.purpose == null || !offer.purpose.equals(request.purpose))) return null;
        if (offer.city == null || request.city == null || !offer.city.equals(request.city)) return null;

        List<String> why = new ArrayList<>();
        List<Part> parts = new ArrayList<>();
        double got = 0;
        int total = c.wCategory + c.wDistrict + c.wPrice + c.wArea + c.wUsage + c.wRooms;
        if (total <= 0) return null;

        // category
        double pc; String nc;
        if (request.categoryId == null) { pc = c.wCategory; nc = "الطلب لم يحدد النوع"; }
        else if (offer.categoryId == null) { pc = c.wCategory * 0.5; nc = "نوع العقار غير معروف"; }
        else if (offer.categoryId.equals(request.categoryId)) { pc = c.wCategory; nc = "نفس النوع"; why.add("نفس التصنيف"); }
        else if (offer.categoryGroup != null && offer.categoryGroup.equals(request.categoryGroup)) {
            pc = c.wCategory * 0.5; nc = "نوع قريب"; why.add("تصنيف قريب");
        } else { pc = 0; nc = "نوع مختلف"; }
        got += pc; parts.add(new Part("نوع العقار", pc, c.wCategory, nc));

        // district
        double pd; String nd;
        if (request.districts.isEmpty()) { pd = c.wDistrict; nd = "الطلب لم يحدد الحي"; }
        else if (offer.districts.isEmpty()) { pd = c.wDistrict * 0.5; nd = "حي العقار غير معروف"; }
        else {
            boolean hit = false;
            for (String d : offer.districts) if (request.districts.contains(d)) { hit = true; break; }
            if (hit) { pd = c.wDistrict; nd = "الحي ضمن أحياء الطلب"; why.add("الحي ضمن أحياء الطلب"); }
            else { pd = c.wDistrict * 0.5; nd = "حي آخر في نفس المدينة"; why.add("حي آخر في نفس المدينة"); }
        }
        got += pd; parts.add(new Part("الحي", pd, c.wDistrict, nd));

        got += rangePart(offer.priceMin, offer.priceMax, request.priceMin, request.priceMax,
                c.wPrice, c.priceTol, c.priceFloor, "السعر", "داخل الميزانية", "الطلب لم يحدد ميزانية", why, parts);
        got += rangePart(offer.areaMin, offer.areaMax, request.areaMin, request.areaMax,
                c.wArea, c.areaTol, c.areaFloor, "المساحة", "داخل النطاق", "الطلب لم يحدد مساحة", why, parts);

        // usage
        double pu; String nu;
        if (request.usage == null) { pu = c.wUsage; nu = "الطلب لم يحدد الاستخدام"; }
        else if (offer.usage == null) { pu = c.wUsage * 0.5; nu = "استخدام العقار غير معروف"; }
        else if (offer.usage.equals(request.usage)) { pu = c.wUsage; nu = "نفس الاستخدام"; why.add("نفس الاستخدام"); }
        else if ("mixed".equals(offer.usage) || "mixed".equals(request.usage)) { pu = c.wUsage * 0.5; nu = "استخدام مختلط"; }
        else { pu = 0; nu = "استخدام مختلف"; }
        got += pu; parts.add(new Part("الاستخدام", pu, c.wUsage, nu));

        // rooms: the offer should have at least what the request asks for
        if (c.wRooms > 0) {
            double pr; String nr;
            if (request.rooms == null) { pr = c.wRooms; nr = "الطلب لم يحدد عدد الغرف"; }
            else if (offer.rooms == null) { pr = c.wRooms * 0.5; nr = "عدد غرف العقار غير معروف"; }
            else if (offer.rooms >= request.rooms) { pr = c.wRooms; nr = "عدد الغرف مناسب (" + offer.rooms + " من " + request.rooms + ")"; why.add("عدد الغرف مناسب"); }
            else if (request.rooms - offer.rooms == 1) { pr = c.wRooms * 0.5; nr = "غرفة أقل من المطلوب (" + offer.rooms + " مقابل " + request.rooms + ")"; why.add("غرفة أقل من المطلوب"); }
            else { pr = 0; nr = "غرف أقل من المطلوب (" + offer.rooms + " مقابل " + request.rooms + ")"; why.add("غرف أقل من المطلوب"); }
            got += pr; parts.add(new Part("عدد الغرف", pr, c.wRooms, nr));
        }

        int score = (int) Math.round(got * 100.0 / total);
        if (purposeOpen) {
            why.add("الطلب لم يحدد الغرض (بيع/إيجار)");
            if (score >= c.exactMin) score = Math.max(c.exactMin - 1, 0);
        }
        // "exact" means 100% on every criterion: any criterion that is not fully met (other district,
        // price/area only within tolerance, near category, unknown value ...) keeps the match "similar"
        for (Part pt : parts) {
            if (pt.max > 0 && pt.got < pt.max && score >= c.exactMin) { score = Math.max(c.exactMin - 1, 0); break; }
        }
        String grade = score >= c.exactMin ? "exact" : (score >= c.similarMin ? "similar" : null);
        return grade == null ? null : new Result(score, grade, why, parts);
    }

    private static boolean pos(Double d) { return d != null && d > 0; }

    /** Full weight if the request left it empty or the offer is inside; half within tolerance; else 0. */
    private static double rangePart(Double oMin, Double oMax, Double rMin, Double rMax, int weight, int tolPct, int floorPct,
                                    String label, String insideText, String emptyText, List<String> why, List<Part> parts) {
        double pts; String note;
        if (!pos(rMin) && !pos(rMax)) { pts = weight; note = emptyText; }
        else if (!pos(oMin) && !pos(oMax)) { pts = weight * 0.5; note = label + " العقار غير محدد"; }
        else {
            double oLo = pos(oMin) ? oMin : oMax, oHi = pos(oMax) ? oMax : oMin;
            if (oLo > oHi) { double t = oLo; oLo = oHi; oHi = t; }
            boolean floored = false;
            double rLo = pos(rMin) ? rMin : 0;
            if (!pos(rMin) && pos(rMax) && floorPct > 0) { rLo = rMax * floorPct / 100.0; floored = true; }
            double rHi = pos(rMax) ? rMax : Double.MAX_VALUE;
            if (oLo <= rHi && rLo <= oHi && floored && oHi < rMax * (1 - tolPct / 100.0)) {
                // the request named a single number: an offer far below it is only a partial match
                pts = weight * 0.5;
                note = label + " أقل من المطلوب بـ " + Math.round((rMax - oHi) / rMax * 100.0) + "%";
                why.add(note);
            }
            else if (oLo <= rHi && rLo <= oHi) { pts = weight; note = label + " " + insideText; why.add(note); }
            else {
                double pct; boolean above;
                if (oLo > rHi) { pct = (oLo - rHi) / rHi * 100.0; above = true; }
                else { pct = (rLo - oHi) / rLo * 100.0; above = false; }
                double shown = (!above && floored) ? (rMax - oHi) / rMax * 100.0 : pct;
                note = label + (above ? " أعلى بـ " : (floored ? " أقل من المطلوب بـ " : " أقل بـ ")) + Math.round(shown) + "%";
                why.add(note);
                pts = pct <= tolPct ? weight * 0.5 : 0;
            }
        }
        parts.add(new Part(label, pts, weight, note));
        return pts;
    }

    /** Arabic-aware name normalization for city and district comparison. */
    public static String norm(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        t = t.replaceAll("[\\u064B-\\u065F\\u0670\\u0640]", "")
             .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
             .replace('ة', 'ه').replace('ى', 'ي')
             .toLowerCase(Locale.ROOT)
             .replaceAll("^(حي|مدينه|محافظه)\\s+", "")
             .replaceAll("\\s+", " ").trim();
        return t.isEmpty() ? null : t;
    }
}
