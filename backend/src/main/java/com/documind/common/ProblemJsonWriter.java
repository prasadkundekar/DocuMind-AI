package com.documind.common;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.MediaType;

/** Writes minimal RFC 9457 {@code application/problem+json} responses from servlet filters and security handlers. */
public final class ProblemJsonWriter {
    public static final String CODE_ACCOUNT_UNAVAILABLE = "ACCOUNT_UNAVAILABLE";

    private ProblemJsonWriter() {}

    public static void write(HttpServletResponse response, int status, String title, String detail) throws IOException {
        write(response, status, title, detail, null);
    }

    public static void write(
            HttpServletResponse response, int status, String title, String detail, String code) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        var body = new StringBuilder(128)
                .append("{\"title\":\"").append(escapeJson(title))
                .append("\",\"status\":").append(status)
                .append(",\"detail\":\"").append(escapeJson(detail)).append('"');
        if (code != null && !code.isBlank()) {
            body.append(",\"code\":\"").append(escapeJson(code)).append('"');
        }
        body.append('}');
        response.getWriter().write(body.toString());
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        var out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
