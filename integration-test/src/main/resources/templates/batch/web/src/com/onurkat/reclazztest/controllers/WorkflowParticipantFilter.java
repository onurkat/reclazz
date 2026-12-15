package com.onurkat.reclazztest.controllers;

import com.onurkat.reclazztest.batch.WorkflowParticipantSetup;
import de.hybris.platform.servicelayer.security.auth.AuthenticationService;
import de.hybris.platform.servicelayer.security.auth.InvalidCredentialsException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

public class WorkflowParticipantFilter extends OncePerRequestFilter {
    private final AuthenticationService authentication;
    public WorkflowParticipantFilter(AuthenticationService authentication) { this.authentication = authentication; }

    @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        String header = req.getHeader("Authorization");
        if (!req.isSecure() || header == null || !header.startsWith("Basic ")) {
            res.sendError(401);
            return;
        }
        String[] pair;
        try {
            pair = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8).split(":", 2);
        } catch (IllegalArgumentException malformed) {
            res.sendError(401);
            return;
        }
        if (pair.length != 2 || !pair[0].equals(WorkflowParticipantSetup.participantUid())) {
            res.sendError(401);
            return;
        }
        try { authentication.login(pair[0], pair[1]); }
        catch (InvalidCredentialsException invalid) {
            res.sendError(401);
            return;
        }
        try { chain.doFilter(req, res); }
        finally { authentication.logout(); }
    }
}
