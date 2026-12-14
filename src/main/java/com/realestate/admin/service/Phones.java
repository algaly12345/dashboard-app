package com.realestate.admin.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Phone helpers for contact buttons. Saudi numbers are normalized to the international form wa.me needs. */
public final class Phones {

    private Phones() { }

    /** Digits only in international form (966...), or null when there is no usable number. */
    public static String wa(String raw) {
        if (raw == null) return null;
        String d = raw.replaceAll("[^0-9]", "");
        if (d.isEmpty()) return null;
        if (d.startsWith("00")) d = d.substring(2);
        if (d.startsWith("966")) return d;
        if (d.startsWith("05") && d.length() == 10) return "966" + d.substring(1);
        if (d.startsWith("5") && d.length() == 9) return "966" + d;
        return d;
    }

    public static String waLink(String raw, String text) {
        String n = wa(raw);
        if (n == null) return null;
        String base = "https://wa.me/" + n;
        return text == null || text.isBlank() ? base : base + "?text=" + URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    public static String tel(String raw) {
        if (raw == null) return null;
        String d = raw.replaceAll("[^0-9+]", "");
        return d.isEmpty() ? null : "tel:" + d;
    }
}
