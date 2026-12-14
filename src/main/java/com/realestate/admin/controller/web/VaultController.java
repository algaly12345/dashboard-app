package com.realestate.admin.controller.web;

import com.realestate.admin.service.VaultMatchService;
import com.realestate.admin.service.VaultService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.LocalDate;
import java.util.Map;

@Controller
@RequestMapping("/vault")
public class VaultController {

    private final VaultService vault;
    private final VaultMatchService matches;

    public VaultController(VaultService vault, VaultMatchService matches) {
        this.vault = vault;
        this.matches = matches;
    }

    @GetMapping("/dashboard")
    public String dashboard(@RequestParam(defaultValue = "30") int period, Model model) {
        int p = (period == 7 || period == 90) ? period : 30;
        model.addAttribute("tableMissing", !vault.tableExists());
        if (vault.tableExists()) {
            model.addAttribute("s", vault.stats(p));
            model.addAttribute("mc", matches.homeCounts());
        }
        model.addAttribute("period", p);
        return "vault-dashboard";
    }

    @GetMapping("/items")
    public String items(@RequestParam(required = false) String q,
                        @RequestParam(required = false) String status,
                        @RequestParam(required = false) String kind,
                        @RequestParam(required = false) String purpose,
                        @RequestParam(required = false) Long categoryId,
                        @RequestParam(required = false) Long regionId,
                        @RequestParam(required = false) String due,
                        @RequestParam(defaultValue = "new") String sort,
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(required = false) String created,
                        @RequestParam(required = false) String from,
                        @RequestParam(required = false) String to,
                        Model model) {
        model.addAttribute("tableMissing", !vault.tableExists());
        if (vault.tableExists()) {
            Map<String, Object> res = vault.search(q, status, kind, purpose, categoryId, regionId, due, sort, page, 20, created, from, to);
            model.addAllAttributes(res);
            try {
                @SuppressWarnings("unchecked")
                java.util.List<java.util.Map<String, Object>> rows = (java.util.List<java.util.Map<String, Object>>) res.get("rows");
                java.util.List<Long> ids = new java.util.ArrayList<>();
                for (java.util.Map<String, Object> r : rows) ids.add(((Number) r.get("id")).longValue());
                java.util.Map<Long, int[]> mc = matches.countsForItems(ids);
                for (java.util.Map<String, Object> r : rows) {
                    int[] c = mc.get(((Number) r.get("id")).longValue());
                    r.put("mExact", c == null ? 0 : c[0]);
                    r.put("mSimilar", c == null ? 0 : c[1]);
                    r.put("mTotal", c == null ? 0 : c[0] + c[1]);
                }
            } catch (RuntimeException ignored) { }
            model.addAttribute("catChips", vault.categoryCounts());
            model.addAttribute("categories", vault.categoryOptions());
            model.addAttribute("regions", vault.regionOptions());
        }
        model.addAttribute("q", q);
        model.addAttribute("fStatus", status);
        model.addAttribute("fKind", kind);
        model.addAttribute("fPurpose", purpose);
        model.addAttribute("fCategory", categoryId);
        model.addAttribute("fRegion", regionId);
        model.addAttribute("fDue", due);
        model.addAttribute("fSort", sort);
        model.addAttribute("fCreated", created);
        model.addAttribute("fFrom", from);
        model.addAttribute("fTo", to);
        model.addAttribute("statusMap", VaultService.STATUS);
        model.addAttribute("kindMap", VaultService.KIND);
        model.addAttribute("purposeMap", VaultService.PURPOSE);
        return "vault-items";
    }

    @GetMapping("/items/{id}/matches")
    public String itemMatches(@PathVariable long id, Model model) {
        model.addAttribute("matches", matches.tableExists() ? matches.forItem(id) : java.util.Collections.emptyList());
        model.addAttribute("itemId", id);
        return "vault-item-matches :: body";
    }

    @GetMapping("/items/{id}")
    public String item(@PathVariable long id, Model model, RedirectAttributes ra) {
        Map<String, Object> it = vault.details(id);
        if (it == null) {
            ra.addFlashAttribute("flash", "السجل غير موجود");
            return "redirect:/vault/items";
        }
        model.addAttribute("it", it);
        model.addAttribute("matches", matches.tableExists() ? matches.forItem(id) : java.util.Collections.emptyList());
        model.addAttribute("statusMap", VaultService.STATUS);
        return "vault-item";
    }

    @PostMapping("/items/{id}/status")
    public String status(@PathVariable long id,
                         @RequestParam String status,
                         @RequestParam(required = false) String followUp,
                         RedirectAttributes ra) {
        LocalDate fu = null;
        if (followUp != null && !followUp.isBlank()) {
            try {
                fu = LocalDate.parse(followUp.trim());
            } catch (RuntimeException e) {
                ra.addFlashAttribute("flash", "تاريخ المتابعة غير صالح");
                return "redirect:/vault/items/" + id;
            }
        }
        ra.addFlashAttribute("flash", vault.updateStatus(id, status, fu) ? "تم حفظ التعديل" : "تعذر الحفظ");
        return "redirect:/vault/items/" + id;
    }

    @PostMapping("/items/{id}/delete")
    public String delete(@PathVariable long id, RedirectAttributes ra) {
        ra.addFlashAttribute("flash", vault.delete(id) ? "تم حذف السجل" : "السجل غير موجود");
        return "redirect:/vault/items";
    }
}
