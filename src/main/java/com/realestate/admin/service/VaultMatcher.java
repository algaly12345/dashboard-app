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

    /**
     * Abaad matching rules: six mandatory criteria must match 100% (type, purpose, usage, city, district;
     * the administrative region follows from the city). Price and area must exist on both sides and make up
     * the percentage (50% each). Anything else (rooms, age, floors ...) is informational only.
     * Returns null when the pair is not a match (mandatory mismatch, incomplete data, or below the minimum).
     */
    public static Result score(Spec offer, Spec request, Config c) {
        if (offer.userId != null && offer.userId.equals(request.userId)) return null;
        // the mandatory criteria: all must be present on both sides and equal
        if (offer.categoryId == null || request.categoryId == null || !offer.categoryId.equals(request.categoryId)) return null;
        if (offer.purpose == null || request.purpose == null || !offer.purpose.equals(request.purpose)) return null;
        if (offer.usage == null || request.usage == null || !offer.usage.equals(request.usage)) return null;
        if (offer.city == null || request.city == null || !offer.city.equals(request.city)) return null;
        if (offer.districts.isEmpty() || request.districts.isEmpty()) return null;
        boolean hit = false;
        for (String d : offer.districts) if (request.districts.contains(d)) { hit = true; break; }
        if (!hit) return null;
        // price and area must be known on both sides
        if (!hasRange(offer.priceMin, offer.priceMax) || !hasRange(request.priceMin, request.priceMax)) return null;
        if (!hasRange(offer.areaMin, offer.areaMax) || !hasRange(request.areaMin, request.areaMax)) return null;

        List<String> why = new ArrayList<>();
        List<Part> parts = new ArrayList<>();
        why.add("نفس التصنيف"); why.add("نفس الغرض"); why.add("نفس الاستخدام"); why.add("نفس المدينة"); why.add("الحي ضمن أحياء الطلب");
        parts.add(new Part("نوع العقار", 100, 100, "متطابق"));
        parts.add(new Part("غرض العقار", 100, 100, "متطابق"));
        parts.add(new Part("استخدام العقار", 100, 100, "متطابق"));
        parts.add(new Part("المدينة", 100, 100, "متطابق"));
        parts.add(new Part("الحي", 100, 100, "الحي ضمن أحياء الطلب"));

        double pc = compat(offer.priceMin, offer.priceMax, request.priceMin, request.priceMax, c.priceTol);
        double ac = compat(offer.areaMin, offer.areaMax, request.areaMin, request.areaMax, c.areaTol);
        long pr = Math.round(pc), ar = Math.round(ac);
        parts.add(new Part("السعر (50%)", pc, 100, "توافق السعر " + pr + "%"));
        parts.add(new Part("المساحة (50%)", ac, 100, "توافق المساحة " + ar + "%"));
        why.add("توافق السعر " + pr + "%");
        why.add("توافق المساحة " + ar + "%");

        int score = (int) Math.round(pc * 0.5 + ac * 0.5);
        if (pc < 100 || ac < 100) score = Math.min(score, 99);   // 100 only when both are complete
        String grade = score >= 100 ? "exact" : (score >= c.similarMin ? "similar" : null);
        return grade == null ? null : new Result(score, grade, why, parts);
    }

    private static boolean pos(Double d) { return d != null && d > 0; }
    private static boolean hasRange(Double a, Double b) { return pos(a) || pos(b); }

    /**
     * Compatibility (0..100) of an offer's value with the request's value.
     * A request range (min and max) or an open-ended minimum ("300 or more") is met when the offer is inside it;
     * a single number is a target. Outside, 100 drops to 0 linearly as the difference reaches spanPct percent.
     */
    private static double compat(Double oMin, Double oMax, Double rMin, Double rMax, int spanPct) {
        double oLo = pos(oMin) ? oMin : oMax, oHi = pos(oMax) ? oMax : oMin;
        if (oLo > oHi) { double t = oLo; oLo = oHi; oHi = t; }
        double lo, hi;
        if (pos(rMin) && pos(rMax)) { lo = Math.min(rMin, rMax); hi = Math.max(rMin, rMax); }
        else if (pos(rMin)) { lo = rMin; hi = Double.MAX_VALUE; }
        else { lo = rMax; hi = rMax; }
        if (oLo <= hi && lo <= oHi) return 100;
        double ref, dist;
        if (oLo > hi) { ref = hi; dist = oLo - hi; } else { ref = lo; dist = lo - oHi; }
        double diffPct = dist / ref * 100.0;
        int span = spanPct <= 0 ? 1 : spanPct;
        return Math.max(0, 100.0 - diffPct * 100.0 / span);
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
