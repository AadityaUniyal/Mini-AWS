package com.minicloud.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;

import java.io.IOException;

/**
 * Error responses from the security chain: 401 when the caller has not proved who they
 * are, 403 when they have but may not do this. The S3 wire endpoints answer in S3's XML
 * error format so AWS SDKs and the AWS CLI show a proper error; everything else gets the
 * API's usual JSON envelope.
 */
public class ApiAuthenticationErrors implements AuthenticationEntryPoint, AccessDeniedHandler {

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException e) throws IOException {
        write(request, response, HttpServletResponse.SC_UNAUTHORIZED,
                "Authentication required: send a Bearer token or sign the request with an access key (SigV4)");
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException e) throws IOException {
        write(request, response, HttpServletResponse.SC_FORBIDDEN, "Access denied");
    }

    private static void write(HttpServletRequest request, HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        if (request.getRequestURI().equals("/s3") || request.getRequestURI().startsWith("/s3/")) {
            response.setContentType("application/xml");
            String code = status == HttpServletResponse.SC_UNAUTHORIZED ? "InvalidAccessKeyId" : "AccessDenied";
            response.getWriter().write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Error><Code>" + code
                    + "</Code><Message>" + message + "</Message></Error>");
            return;
        }
        if (status == HttpServletResponse.SC_UNAUTHORIZED) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        response.setContentType("application/json");
        response.getWriter().write("{\"success\":false,\"message\":\"" + message + "\",\"data\":null}");
    }
}
