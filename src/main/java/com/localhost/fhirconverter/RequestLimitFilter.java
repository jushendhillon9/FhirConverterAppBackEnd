package com.localhost.fhirconverter;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Per-client request rate and body size limits. */
@Component
public class RequestLimitFilter extends OncePerRequestFilter {
    private final RateLimiter limiter;
    private final int perMinute;
    private final long maxBytes;

    public RequestLimitFilter(RateLimiter limiter,
            @Value("${limits.requests-per-minute}") int perMinute,
            @Value("${limits.max-body-bytes}") long maxBytes) {
        this.limiter = limiter;
        this.perMinute = perMinute;
        this.maxBytes = maxBytes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Vercel overwrites X-Forwarded-For with the real client address.
        String forwarded = request.getHeader("X-Forwarded-For");
        String client = forwarded == null ? request.getRemoteAddr() : forwarded.split(",")[0].trim();
        if (!"OPTIONS".equals(request.getMethod()) && !limiter.allow("ip:" + client, perMinute, 60_000L)) {
            response.sendError(429, "Too many requests");
            return;
        }
        if (request.getContentLengthLong() > maxBytes) {
            response.sendError(413, "Request too large");
            return;
        }
        chain.doFilter(capped(request), response);
    }

    /** Also caps bodies sent without a Content-Length. */
    private HttpServletRequest capped(HttpServletRequest request) {
        return new HttpServletRequestWrapper(request) {
            @Override
            public ServletInputStream getInputStream() throws IOException {
                ServletInputStream in = super.getInputStream();
                return new ServletInputStream() {
                    private long seen;

                    private int count(int n) throws IOException {
                        if (n > 0 && (seen += n) > maxBytes) {
                            throw new IOException("Request too large");
                        }
                        return n;
                    }

                    @Override
                    public int read() throws IOException {
                        int b = in.read();
                        if (b >= 0) count(1);
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        return count(in.read(b, off, len));
                    }

                    @Override
                    public boolean isFinished() { return in.isFinished(); }

                    @Override
                    public boolean isReady() { return in.isReady(); }

                    @Override
                    public void setReadListener(ReadListener listener) { in.setReadListener(listener); }
                };
            }
        };
    }
}
