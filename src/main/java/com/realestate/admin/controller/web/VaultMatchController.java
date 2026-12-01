package com.realestate.admin.controller.web;

import com.realestate.admin.service.VaultMatchService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Map;

@Controller
@RequestMapping("/vault/matches")
public class VaultMatchController {

    private final VaultMatchService svc;

    public VaultMatchController(VaultMatchService svc) {
        this.svc = svc;
    }

    @GetMapping
    public String inbox(@RequestParam(required = false) String status,
                        @RequestParam(required = false) String kind,
                        @RequestParam(required = false) String grade,
                        @RequestParam(required = false) String q,
                        @RequestParam(defaultValue = "0") int page,
                        Model model) {
        boolean ok = svc.tableExists();
        model.addAttribute("tableMissing", !ok);
        if (ok) {
            model.addAllAttributes(svc.inbox(status, kind, grade, q, page, 20));
            model.addAttribute("counts", svc.counts());
            model.addAttribute("mc", svc.homeCounts());
        }
        model.addAttribute("lastRun", svc.lastRun());
        model.addAttribute("statusMap", VaultMatchService.MSTATUS);
        model.addAttribute("fStatus", status);
        model.addAttribute("fKind", kind);
        model.addAttribute("fGrade", grade);
        model.addAttribute("q", q);
        return "vault-matches";
    }

    @PostMapping("/run")
    public String run(RedirectAttributes ra) {
        ra.addFlashAttribute("flash", svc.runCycle());
        return "redirect:/vault/matches";
    }

    @PostMapping("/{id}/status")
    public String status(@PathVariable long id, @RequestParam String status,
                         @RequestParam(required = false) String back, RedirectAttributes ra) {
        svc.setStatus(id, status);
        return back != null && back.startsWith("/vault/") ? "redirect:" + back : "redirect:/vault/matches";
    }

    @GetMapping("/{id}/detail")
    public String detail(@PathVariable long id, Model model) {
        Map<String, Object> d = svc.detail(id);
        model.addAttribute("d", d);
        return "vault-match-detail :: body";
    }

    @GetMapping("/settings")
    public String settings(Model model) {
        model.addAttribute("keys", VaultMatchService.SETTING_KEYS);
        model.addAttribute("vals", svc.settingsValues());
        return "vault-match-settings";
    }

    @PostMapping("/settings")
    public String saveSettings(@RequestParam Map<String, String> form, RedirectAttributes ra) {
        String err = svc.saveSettings(form);
        ra.addFlashAttribute(err == null ? "flash" : "error", err == null ? "تم حفظ إعدادات المطابقة. تسري في الدورة القادمة." : err);
        return "redirect:/vault/matches/settings";
    }

    @GetMapping("/diagnostics")
    public String diagnostics(Model model) {
        model.addAttribute("diag", svc.diagnostics());
        return "vault-match-diagnostics";
    }
}
