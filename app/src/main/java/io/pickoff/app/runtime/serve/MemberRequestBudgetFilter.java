package io.pickoff.app.runtime.serve;

import io.pickoff.app.runtime.database.MemberRequestBudget;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

final class MemberRequestBudgetFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try (var budget = MemberRequestBudget.open()) {
            chain.doFilter(request, response);
        }
    }
}
