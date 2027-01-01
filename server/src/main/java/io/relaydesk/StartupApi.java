package io.relaydesk;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** The servlet can accept requests while runners are still restoring the database. */
@RestController
class StartupApi implements WebMvcConfigurer {
    private final StartupReadiness readiness;

    StartupApi(StartupReadiness readiness) {
        this.readiness = readiness;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                readiness.requireReady();
                return true;
            }
        }).addPathPatterns("/api/**");
    }

    record Ready(String application, boolean ready) {}

    @GetMapping("/api/readiness")
    ResponseEntity<Ready> readiness() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Ready("RelayDesk", true));
    }
}
