package com.realestate.admin.controller.web;

import com.realestate.admin.service.VaultMatchService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.http.ResponseEntity;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@Controller
@RequestMapping("/vault/all-matches")
public class AllMatchesController {

    private static final String[] KEYS = {"q", "grade", "offerSrc", "requestSrc", "status", "created", "sort"};
    private final VaultMatchService matches;

    public AllMatchesController(VaultMatchService matches) {
        this.matches = matches;
    }

    @GetMapping
    public String list(@RequestParam Map<String, String> params, Model model) {
        int page = 0;
        try {
            page = Integer.parseInt(params.getOrDefault("page", "0"));
        } catch (NumberFormatException ignored) {
            page = 0;
        }
        Map<String, Object> res;
        try {
            res = matches.allMatchesPage(params, page, 20);
        } catch (RuntimeException e) {
            model.addAttribute("error", "تعذر حساب المطابقات: " + e.getMessage());
            res = new java.util.LinkedHashMap<>();
            res.put("rows", new java.util.ArrayList<>());
            res.put("total", 0); res.put("page", 0); res.put("pages", 1);
            res.put("exact", 0); res.put("similar", 0); res.put("fresh", 0); res.put("all", 0);
        }
        StringBuilder qs = new StringBuilder();
        for (String k : KEYS) {
            String v = params.get(k);
            if (v != null && !v.isEmpty()) {
                qs.append(k).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)).append('&');
            }
        }
        int p = (Integer) res.get("page"), pages = (Integer) res.get("pages");
        model.addAttribute("rows", res.get("rows"));
        model.addAttribute("total", res.get("total"));
        model.addAttribute("page", p);
        model.addAttribute("pages", pages);
        model.addAttribute("first", p <= 0);
        model.addAttribute("last", p >= pages - 1);
        model.addAttribute("k", res);
        model.addAttribute("f", params);
        model.addAttribute("qs", qs.toString());
        model.addAttribute("statuses", VaultMatchService.PAIR_STATUS_LABELS);
        model.addAttribute("partyStatuses", VaultMatchService.PARTY_STATUS_LABELS);
        model.addAttribute("openKey", params.get("open"));
        return "all-matches";
    }

    @GetMapping("/detail")
    public String detail(@RequestParam("key") String key, Model model) {
        model.addAttribute("d", matches.allMatchDetail(key));
        return "all-match-detail :: body";
    }

    @PostMapping("/status")
    @ResponseBody
    public ResponseEntity<String> status(@RequestParam("key") String key, @RequestParam("status") String status,
                                         @RequestParam(value = "note", required = false) String note,
                                         @RequestParam(value = "offerSt", required = false) String offerSt,
                                         @RequestParam(value = "requestSt", required = false) String requestSt) {
        return matches.setPairStatus(key, status, note, offerSt, requestSt) ? ResponseEntity.ok("ok") : ResponseEntity.badRequest().body("bad");
    }
}
