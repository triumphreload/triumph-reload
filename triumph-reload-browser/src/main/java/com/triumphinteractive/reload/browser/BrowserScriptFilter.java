package com.triumphinteractive.reload.browser;

import java.io.ByteArrayOutputStream;
import java.io.FilterWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.util.Locale;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/** Bounded, synchronous HTML injection. Streaming flushes switch permanently to passthrough. */
public final class BrowserScriptFilter implements Filter {
    private static final int MAX_HTML_BYTES = 2_000_000;
    private final BrowserConfig config;

    public BrowserScriptFilter(final BrowserConfig config) {
        this.config = config;
    }

    @Override
    public void doFilter(final jakarta.servlet.ServletRequest request,
                         final jakarta.servlet.ServletResponse response,
                         final FilterChain chain) throws IOException, ServletException {
        if (!config.enabled() || !(request instanceof HttpServletRequest httpRequest)
            || !(response instanceof HttpServletResponse httpResponse)
            || !BrowserAccess.allowsTransportPeer(httpRequest) || httpResponse.isCommitted()
            || !"GET".equals(httpRequest.getMethod()) || httpRequest.isAsyncStarted()
            || httpRequest.getRequestURI().startsWith(httpRequest.getContextPath() + config.path() + "/")) {
            chain.doFilter(request, response);
            return;
        }
        final CapturingResponse capture = new CapturingResponse(httpResponse, httpRequest,
            new BrowserConfig(true, httpRequest.getContextPath() + config.path()));
        chain.doFilter(new jakarta.servlet.http.HttpServletRequestWrapper(httpRequest) {
            @Override
            public jakarta.servlet.AsyncContext startAsync() {
                // Retain the response wrapper for no-arg async writers, including writes after return.
                return startAsync(this, capture);
            }

            @Override
            public jakarta.servlet.AsyncContext startAsync(final jakarta.servlet.ServletRequest asyncRequest,
                                                          final jakarta.servlet.ServletResponse asyncResponse) {
                try {
                    capture.drainWriter();
                    capture.passThrough();
                } catch (final IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
                return super.startAsync(asyncRequest, asyncResponse);
            }
        }, capture);
        capture.finish();
    }

    private static final class CapturingResponse extends HttpServletResponseWrapper {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private ServletOutputStream stream;
        private PrintWriter writer;
        private boolean passthrough;
        private boolean draining;
        private boolean discarding;
        private Long contentLength;
        private Charset charset;

        private final HttpServletRequest request;
        private final BrowserConfig config;

        private CapturingResponse(final HttpServletResponse response, final HttpServletRequest request,
                                  final BrowserConfig config) {
            super(response);
            this.request = request;
            this.config = config;
        }

        @Override
        public void setCharacterEncoding(final String encoding) {
            if (writer == null) {
                super.setCharacterEncoding(encoding);
            }
        }

        @Override
        public void setCharacterEncoding(final Charset encoding) {
            setCharacterEncoding(encoding == null ? null : encoding.name());
        }

        @Override
        public void setContentType(final String type) {
            super.setContentType(type);
            if (writer != null) {
                super.setCharacterEncoding((String) null);
                super.setCharacterEncoding(charset.name());
            }
        }

        @Override
        public void setLocale(final Locale locale) {
            super.setLocale(locale);
            if (writer != null) {
                super.setCharacterEncoding(charset.name());
            }
        }

        @Override
        public void setContentLength(final int length) {
            setContentLengthLong(length);
        }

        @Override
        public void setContentLengthLong(final long length) {
            contentLength = length;
            if (passthrough) {
                super.setContentLengthLong(length);
            }
        }

        @Override
        public void setHeader(final String name, final String value) {
            if ("Content-Type".equalsIgnoreCase(name)) {
                setContentType(value);
            } else if ("Content-Length".equalsIgnoreCase(name) && !passthrough) {
                contentLength = value == null ? null : Long.valueOf(value);
            } else {
                super.setHeader(name, value);
            }
        }

        @Override
        public void addHeader(final String name, final String value) {
            if ("Content-Length".equalsIgnoreCase(name) || "Content-Type".equalsIgnoreCase(name)) {
                setHeader(name, value);
            } else {
                super.addHeader(name, value);
            }
        }

        @Override
        public void setIntHeader(final String name, final int value) {
            setHeader(name, Integer.toString(value));
        }

        @Override
        public void addIntHeader(final String name, final int value) {
            addHeader(name, Integer.toString(value));
        }

        @Override
        public ServletOutputStream getOutputStream() {
            if (writer != null) {
                throw new IllegalStateException("getWriter() already called");
            }
            return output();
        }

        private ServletOutputStream output() {
            if (stream == null) {
                stream = new ServletOutputStream() {
                    @Override
                    public boolean isReady() {
                        try {
                            return !passthrough || CapturingResponse.super.getOutputStream().isReady();
                        } catch (final IOException failure) {
                            return false;
                        }
                    }

                    @Override
                    public void setWriteListener(final WriteListener listener) {
                        try {
                            passThrough();
                            CapturingResponse.super.getOutputStream().setWriteListener(listener);
                        } catch (final IOException failure) {
                            listener.onError(failure);
                        }
                    }

                    @Override
                    public void write(final int value) throws IOException {
                        write(new byte[] {(byte) value}, 0, 1);
                    }

                    @Override
                    public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                        if (discarding) {
                            return;
                        }
                        if (!passthrough && (buffer.size() + (long) length > MAX_HTML_BYTES || encoded()
                            || getContentType() != null && !html())) {
                            passThrough();
                        }
                        if (passthrough) {
                            CapturingResponse.super.getOutputStream().write(bytes, offset, length);
                        } else {
                            buffer.write(bytes, offset, length);
                        }
                    }

                    @Override
                    public void flush() throws IOException {
                        if (!draining) {
                            // SiteMesh flushes the decorated document before the filter returns.
                            // Partial and streaming writes must still be forwarded immediately.
                            if (!passthrough && html() && buffer.size() > 0 && !request.isAsyncStarted()
                                && StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                                    frame.getClassName().equals("org.sitemesh.webmvc.SiteMeshView")
                                        && frame.getMethodName().equals("doRender")))) {
                                publishHtml(true);
                            }
                            passThrough();
                            CapturingResponse.super.flushBuffer();
                        }
                    }

                    @Override
                    public void close() throws IOException {
                        flush();
                    }
                };
            }
            return stream;
        }

        @Override
        public PrintWriter getWriter() {
            if (writer == null) {
                if (stream != null) {
                    throw new IllegalStateException("getOutputStream() already called");
                }
                charset = Charset.forName(getCharacterEncoding());
                super.setCharacterEncoding(charset.name());
                // Keep no private encoded bytes pending between writes. Async completion flushes
                // the container's byte buffer, but cannot flush this wrapper's private writer.
                writer = new PrintWriter(new FilterWriter(new OutputStreamWriter(output(), charset)) {
                    @Override
                    public void write(final int value) throws IOException {
                        super.write(value);
                        drainWriter();
                    }

                    @Override
                    public void write(final char[] chars, final int offset, final int length) throws IOException {
                        super.write(chars, offset, length);
                        drainWriter();
                    }

                    @Override
                    public void write(final String text, final int offset, final int length) throws IOException {
                        super.write(text, offset, length);
                        drainWriter();
                    }
                });
            }
            return writer;
        }

        @Override
        public void flushBuffer() throws IOException {
            drainWriter();
            passThrough();
            super.flushBuffer();
        }

        @Override
        public void resetBuffer() {
            super.resetBuffer();
            discarding = true;
            try {
                drainWriter();
            } finally {
                discarding = false;
            }
            buffer.reset();
        }

        @Override
        public void reset() {
            super.reset();
            buffer.reset();
            writer = null;
            charset = null;
            stream = null;
            contentLength = null;
            passthrough = false;
        }

        @Override
        public void sendError(final int status, final String message) throws IOException {
            writer = null;
            buffer.reset();
            passthrough = true;
            super.sendError(status, message);
        }

        @Override
        public void sendError(final int status) throws IOException {
            sendError(status, null);
        }

        @Override
        public void sendRedirect(final String location) throws IOException {
            sendRedirect(location, SC_FOUND, true);
        }

        @Override
        public void sendRedirect(final String location, final int status) throws IOException {
            sendRedirect(location, status, true);
        }

        @Override
        public void sendRedirect(final String location, final boolean clearBuffer) throws IOException {
            sendRedirect(location, SC_FOUND, clearBuffer);
        }

        @Override
        public void sendRedirect(final String location, final int status, final boolean clearBuffer) throws IOException {
            if (clearBuffer) {
                resetBuffer();
            } else {
                drainWriter();
                passThrough();
            }
            passthrough = true;
            super.sendRedirect(location, status, clearBuffer);
        }

        private void drainWriter() {
            if (writer != null) {
                draining = true;
                try {
                    writer.flush();
                } finally {
                    draining = false;
                }
            }
        }

        private void passThrough() throws IOException {
            if (!passthrough) {
                passthrough = true;
                if (contentLength != null) {
                    super.setContentLengthLong(contentLength);
                }
                if (buffer.size() > 0) {
                    buffer.writeTo(super.getOutputStream());
                }
                buffer.reset();
            }
        }

        private boolean html() {
            final String type = getContentType();
            return type != null && "text/html".equals(type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT));
        }

        private boolean encoded() {
            final String encoding = getHeader("Content-Encoding");
            return encoding != null && !"identity".equalsIgnoreCase(encoding);
        }

        private boolean attachment() {
            final String disposition = getHeader("Content-Disposition");
            return disposition != null
                && "attachment".equalsIgnoreCase(disposition.split(";", 2)[0].trim());
        }

        private void finish() throws IOException {
            drainWriter();
            if (!passthrough && !request.isAsyncStarted()) {
                publishHtml(false);
            }
            passThrough();
        }

        private void publishHtml(final boolean requireCompleteDocument) throws IOException {
            if (!isCommitted() && html() && !encoded() && !attachment() && getStatus() == 200
                && getHeader("Content-Range") == null) {
                final Charset encoding = charset == null ? Charset.forName(getCharacterEncoding()) : charset;
                final String html = buffer.toString(encoding);
                if (requireCompleteDocument && !html.stripTrailing().endsWith("</html>")) {
                    return;
                }
                final String injected = BrowserClientScript.inject(html, config);
                if (injected != null) {
                    final byte[] bytes = injected.getBytes(encoding);
                    super.setContentLength(bytes.length);
                    super.setHeader("ETag", null);
                    super.getOutputStream().write(bytes);
                    buffer.reset();
                    passthrough = true;
                }
            }
        }
    }
}
