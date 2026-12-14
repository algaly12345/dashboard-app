package com.realestate.admin.controller.web;

import com.realestate.admin.service.RequestService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Map;

@Controller
@RequestMapping("/requests")
public class RequestController {

    private final RequestService requests;

    public RequestController(RequestService requests) {
        this.requests = requests;
    }

    @GetMapping
    public String list(@RequestParam Map<String, String> params, Model model) {
        boolean ok = requests.tableExists();
        model.addAttribute("tableMissing", !ok);
        if (ok) {
            int page = 0;
            try {
                page = Integer.parseInt(params.getOrDefault("page", "0"));
            } catch (NumberFormatException ignored) {
                page = 0;
            }
            model.addAllAttributes(requests.search(params, page, 20));
            model.addAttribute("opt", requests.filterOptions());
            model.addAttribute("kpi", requests.counters());
        }
        model.addAttribute("f", params);
        return "requests";
    }

    @GetMapping("/{id}/detail")
    public String detail(@PathVariable long id, Model model) {
        model.addAttribute("d", requests.detail(id));
        return "request-detail :: body";
    }
}
