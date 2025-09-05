package com.google.ondevicepersonalization.federatedcompute.shuffler.common.config.gcp;

import jakarta.servlet.*;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;
import java.util.zip.GZIPInputStream;
import org.springframework.stereotype.Component;

public class GzipDecompressFilter implements Filter {
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest httpRequest = (HttpServletRequest) request;

        if ("gzip".equalsIgnoreCase(httpRequest.getHeader("Content-Encoding"))) {
            // Wrap the request InputStream with GZIPInputStream
            ServletRequest wrappedRequest = new HttpServletRequestWrapper(httpRequest) {
                @Override
                public ServletInputStream getInputStream() throws IOException {
                    return new ServletInputStream() {
                        private final GZIPInputStream gzipStream = new GZIPInputStream(httpRequest.getInputStream());

                        @Override
                        public int read() throws IOException {
                            return gzipStream.read();
                        }

                        @Override
                        public boolean isFinished() {
                            try {
                                return gzipStream.available() == 0;
                            } catch (IOException e) {
                                return false;
                            }
                        }

                        @Override
                        public boolean isReady() {
                            return true; // Blocking I/O, always ready
                        }

                        @Override
                        public void setReadListener(ReadListener readListener) {
                            // Not using non-blocking IO; no-op
                        }
                    };
                }
            };
            chain.doFilter(wrappedRequest, response);
        } else {
            chain.doFilter(request, response);
        }
    }

    @Override
    public void destroy() {
        // No resources to clean up
    }

    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        // No initialization needed
    }
}
