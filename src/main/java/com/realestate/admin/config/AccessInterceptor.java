package com.realestate.admin.config;

import com.realestate.admin.service.AccessService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Enforces role permissions on every dashboard URL. Admins without a role keep full access. */
@Configuration
public class AccessInterceptor implements WebMvcConfigurer, HandlerInterceptor {

    private final AccessService access;

    public AccessInterceptor(AccessService access) {
        this.access = access;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        String perm = AccessService.required(req.getMethod(), path);
        if (perm == null) return true;
        Long id = access.currentAdminId();
        if (id == null || access.allowed(id, perm)) return true;
        String accept = req.getHeader("Accept");
        boolean page = "GET".equals(req.getMethod()) && accept != null && accept.contains("text/html")
                && req.getHeader("X-Requested-With") == null;
        if (page) res.sendRedirect(req.getContextPath() + "/access/denied?need=" + perm);
        else res.sendError(HttpServletResponse.SC_FORBIDDEN, "Forbidden");
        return false;
    }
}
