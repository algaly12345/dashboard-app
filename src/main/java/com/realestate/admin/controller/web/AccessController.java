package com.realestate.admin.controller.web;

import com.realestate.admin.service.AccessService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Controller
@RequestMapping("/access")
public class AccessController {

    private final AccessService access;

    public AccessController(AccessService access) {
        this.access = access;
    }

    @GetMapping("/denied")
    public String denied(@RequestParam(required = false) String need, Model model) {
        model.addAttribute("need", need);
        return "access-denied";
    }

    // ---------------------------------------------------------------- roles

    @GetMapping("/roles")
    public String roles(Model model) {
        model.addAttribute("roles", access.roles());
        return "access-roles";
    }

    @GetMapping("/roles/new")
    public String newRole(Model model) {
        model.addAttribute("role", null);
        model.addAttribute("perms", new HashSet<String>());
        model.addAttribute("modules", AccessService.MODULES);
        return "access-role-form";
    }

    @GetMapping("/roles/{id}")
    public String editRole(@PathVariable long id, Model model, RedirectAttributes ra) {
        Map<String, Object> r = access.role(id);
        if (r == null) {
            ra.addFlashAttribute("error", "الدور غير موجود");
            return "redirect:/access/roles";
        }
        model.addAttribute("role", r);
        model.addAttribute("perms", r.get("perms"));
        model.addAttribute("modules", AccessService.MODULES);
        return "access-role-form";
    }

    @PostMapping("/roles")
    public String createRole(@RequestParam String name,
                             @RequestParam(required = false) String description,
                             @RequestParam(required = false) String sup,
                             @RequestParam(required = false) List<String> perm,
                             RedirectAttributes ra) {
        if (name == null || name.isBlank()) {
            ra.addFlashAttribute("error", "اسم الدور مطلوب");
            return "redirect:/access/roles/new";
        }
        access.createRole(name.trim(), description, sup != null, perm);
        ra.addFlashAttribute("flash", "تم إنشاء الدور");
        return "redirect:/access/roles";
    }

    @PostMapping("/roles/{id}")
    public String updateRole(@PathVariable long id,
                             @RequestParam String name,
                             @RequestParam(required = false) String description,
                             @RequestParam(required = false) String sup,
                             @RequestParam(required = false) List<String> perm,
                             RedirectAttributes ra) {
        if (name == null || name.isBlank()) {
            ra.addFlashAttribute("error", "اسم الدور مطلوب");
            return "redirect:/access/roles/" + id;
        }
        access.updateRole(id, name.trim(), description, sup != null, perm);
        ra.addFlashAttribute("flash", "تم حفظ الدور. تسري الصلاحيات خلال 30 ثانية.");
        return "redirect:/access/roles";
    }

    @PostMapping("/roles/{id}/delete")
    public String deleteRole(@PathVariable long id, RedirectAttributes ra) {
        String err = access.deleteRole(id);
        if (err == null) ra.addFlashAttribute("flash", "تم حذف الدور");
        else ra.addFlashAttribute("error", err);
        return "redirect:/access/roles";
    }

    // ---------------------------------------------------------------- admins

    @GetMapping("/admins")
    public String admins(Model model) {
        model.addAttribute("admins", access.admins());
        model.addAttribute("roles", access.roles());
        model.addAttribute("me", access.currentAdminId());
        return "access-admins";
    }

    @GetMapping("/admins/new")
    public String newAdmin(Model model) {
        model.addAttribute("roles", access.roles());
        return "access-admin-form";
    }

    @PostMapping("/admins")
    public String createAdmin(@RequestParam String name,
                              @RequestParam String email,
                              @RequestParam(required = false) String phone,
                              @RequestParam String password,
                              @RequestParam String confirmPassword,
                              @RequestParam(required = false) Long roleId,
                              RedirectAttributes ra) {
        if (!password.equals(confirmPassword)) {
            ra.addFlashAttribute("error", "كلمتا المرور غير متطابقتين");
            return "redirect:/access/admins/new";
        }
        String err;
        try {
            err = access.createAdmin(name, email, phone, password, roleId);
        } catch (RuntimeException e) {
            err = "تعذر الإنشاء: " + e.getMessage();
        }
        if (err != null) {
            ra.addFlashAttribute("error", err);
            return "redirect:/access/admins/new";
        }
        ra.addFlashAttribute("flash", "تم إنشاء المشرف وإسناد الدور");
        return "redirect:/access/admins";
    }

    @PostMapping("/admins/{id}/role")
    public String assign(@PathVariable long id, @RequestParam(required = false) Long roleId, RedirectAttributes ra) {
        Long me = access.currentAdminId();
        if (me != null && me == id) {
            ra.addFlashAttribute("error", "لا يمكنك تغيير دورك بنفسك");
            return "redirect:/access/admins";
        }
        access.assignRole(id, roleId);
        ra.addFlashAttribute("flash", "تم تغيير الدور");
        return "redirect:/access/admins";
    }

    @PostMapping("/admins/{id}/password")
    public String password(@PathVariable long id, @RequestParam String password, RedirectAttributes ra) {
        if (password == null || password.length() < 8) {
            ra.addFlashAttribute("error", "كلمة المرور يجب ألا تقل عن 8 أحرف");
        } else {
            access.resetPassword(id, password);
            ra.addFlashAttribute("flash", "تم تغيير كلمة المرور");
        }
        return "redirect:/access/admins";
    }
}
