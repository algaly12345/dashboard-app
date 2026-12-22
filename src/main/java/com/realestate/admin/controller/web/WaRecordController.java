package com.realestate.admin.controller.web;

import com.realestate.admin.service.VaultMatchService;
import com.realestate.admin.service.WaRecordService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@Controller
@RequestMapping("/wa")
public class WaRecordController {

    private final WaRecordService wa;
    private final VaultMatchService matches;

    public WaRecordController(WaRecordService wa, VaultMatchService matches) {
        this.wa = wa;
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
        java.util.Map<Long, int[]> counts = new java.util.HashMap<>();
        try {
            counts = matches.waCounts();
        } catch (RuntimeException ignored) { }
        java.util.Set<Long> only = null;
        String matched = params.get("matched");
        if ("yes".equals(matched) || "no".equals(matched)) {
            only = new java.util.HashSet<>();
            for (java.util.Map.Entry<Long, int[]> e : counts.entrySet()) {
                boolean has = e.getValue()[0] + e.getValue()[1] > 0;
                if (has == "yes".equals(matched)) only.add(e.getKey());
            }
        }
        java.util.Map<String, Object> res = wa.search(params, page, 20, only);
        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, Object>> rows = (java.util.List<java.util.Map<String, Object>>) res.get("rows");
        for (java.util.Map<String, Object> r : rows) {
            int[] cnt = counts.get(((Number) r.get("id")).longValue());
            r.put("mExact", cnt == null ? 0 : cnt[0]);
            r.put("mSimilar", cnt == null ? 0 : cnt[1]);
            r.put("mTotal", cnt == null ? 0 : cnt[0] + cnt[1]);
            r.put("mEligible", cnt != null);
        }
        model.addAllAttributes(res);
        model.addAttribute("kpi", wa.counters());
        model.addAttribute("opt", wa.options());
        model.addAttribute("f", params);
        model.addAttribute("apiConfigured", wa.apiConfigured());
        model.addAttribute("lastSync", wa.lastSync());
        model.addAttribute("openId", params.get("open"));
        return "wa-records";
    }

    @GetMapping("/{id}/detail")
    public String detail(@PathVariable long id, Model model) {
        model.addAttribute("d", wa.detail(id));
        java.util.List<java.util.Map<String, Object>> found = java.util.Collections.emptyList();
        try {
            found = matches.waMatches(id, 40);
        } catch (RuntimeException ignored) { }
        long exact = found.stream().filter(m -> "exact".equals(m.get("grade"))).count();
        model.addAttribute("found", found);
        model.addAttribute("exactCount", exact);
        model.addAttribute("similarCount", found.size() - exact);
        return "wa-record-detail :: body";
    }

    @PostMapping("/{id}/admin")
    public String admin(@PathVariable long id,
                        @RequestParam String status,
                        @RequestParam(required = false) String note,
                        @RequestParam(required = false) String followUp,
                        RedirectAttributes ra) {
        ra.addFlashAttribute("flash", wa.updateAdmin(id, status, note, followUp) ? "تم حفظ المتابعة" : "تعذر الحفظ، تحقق من التاريخ والحالة");
        return "redirect:/wa?open=" + id;
    }

    @PostMapping("/sync")
    public String sync(RedirectAttributes ra) {
        ra.addFlashAttribute("flash", wa.sync());
        return "redirect:/wa";
    }

    @PostMapping("/import")
    public String importJson(@RequestParam(required = false) String payload,
                             @RequestParam(required = false) MultipartFile file,
                             RedirectAttributes ra) {
        String json = payload;
        try {
            if (file != null && !file.isEmpty()) json = new String(file.getBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            ra.addFlashAttribute("flash", "تعذر قراءة الملف");
            return "redirect:/wa";
        }
        ra.addFlashAttribute("flash", wa.importJson(json));
        return "redirect:/wa";
    }
}
