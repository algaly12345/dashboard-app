package com.realestate.admin.controller.web;

import com.realestate.admin.service.VaultMatchService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Modal body for the estates list: the app requests that match one estate. */
@Controller
public class EstateRequestsController {

    private final VaultMatchService matches;

    public EstateRequestsController(VaultMatchService matches) {
        this.matches = matches;
    }

    @GetMapping("/estates/{id}/matching-requests")
    public String list(@PathVariable long id, Model model) {
        List<Map<String, Object>> rows;
        try {
            rows = matches.requestsForEstate(id, 60);
        } catch (RuntimeException e) {
            rows = Collections.emptyList();
        }
        model.addAttribute("rows", rows);
        model.addAttribute("estateId", id);
        model.addAttribute("estate", matches.estateSummary(id));
        long exact = rows.stream().filter(r -> "exact".equals(r.get("grade"))).count();
        model.addAttribute("exactCount", exact);
        model.addAttribute("similarCount", rows.size() - exact);
        return "estate-matching-requests :: body";
    }
}
