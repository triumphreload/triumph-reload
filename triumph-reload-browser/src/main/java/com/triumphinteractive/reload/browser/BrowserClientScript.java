package com.triumphinteractive.reload.browser;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Browser client that refreshes after a committed reload and shows compile failures.
 */
public final class BrowserClientScript {
    static final String MARKER = "triumph-browser-client";
    private static final Pattern PLACEHOLDER = Pattern.compile("__EVENTS_URL__|__CONTEXT_PATH__");
    private static final String SOURCE = """
        (function () {
          if (window.__triumphBrowser) { return; }
          window.__triumphBrowser = true;
          var eventsUrl = __EVENTS_URL__;
          var contextPath = __CONTEXT_PATH__;
          var overlayId = "triumph-reload-overlay";
          function clearOverlay() {
            var existing = document.getElementById(overlayId);
            if (existing) { existing.remove(); }
          }
          function showError(payload) {
            clearOverlay();
            var root = document.createElement("div");
            root.id = overlayId;
            root.setAttribute("role", "alert");
            root.style.cssText = "position:fixed;z-index:2147483647;left:16px;right:16px;top:16px;"
              + "max-height:70vh;overflow:auto;background:#1f1a17;color:#f6f1ea;border:2px solid #c4554a;"
              + "border-radius:8px;padding:16px 18px;font:14px/1.45 ui-sans-serif,system-ui,sans-serif;"
              + "box-shadow:0 12px 40px rgba(0,0,0,.35)";
            var dismiss = document.createElement("button");
            dismiss.type = "button";
            dismiss.textContent = "Dismiss";
            dismiss.style.cssText = "float:right;background:#f6f1ea;color:#1f1a17;border:0;"
              + "border-radius:4px;padding:4px 10px;cursor:pointer";
            dismiss.onclick = function () { root.remove(); };
            var title = document.createElement("strong");
            title.textContent = "Triumph reload failed";
            var status = document.createElement("p");
            status.textContent = "Last good: " + (payload.lastGood || "none");
            root.appendChild(dismiss);
            root.appendChild(title);
            root.appendChild(status);
            var items = payload.diagnostics || [];
            if (!items.length) {
              var only = document.createElement("p");
              only.textContent = payload.message || "Reload failed.";
              root.appendChild(only);
            } else {
              var list = document.createElement("ul");
              for (var i = 0; i < items.length; i++) {
                var item = document.createElement("li");
                var diag = items[i];
                item.textContent = (diag.file || "unknown") + ":" + (diag.line || 0) + " "
                  + (diag.message || "");
                list.appendChild(item);
              }
              root.appendChild(list);
            }
            (document.body || document.documentElement).appendChild(root);
          }
          function hotSwap(files) {
            var links = document.querySelectorAll("link[rel~='stylesheet']");
            if (!files.length) { location.reload(); return; }
            for (var i = 0; i < files.length; i++) {
              var swapped = false;
              var name = String(files[i] || "");
              if (name.indexOf("/") < 0) { location.reload(); return; }
              if (name.charAt(0) !== "/") { name = "/" + name; }
              name = contextPath + name;
              for (var j = 0; j < links.length; j++) {
                var href = links[j].getAttribute("href") || "";
                var url = new URL(href, document.baseURI || location.href);
                if (url.origin === new URL(location.href).origin && decodeURIComponent(url.pathname) === name) {
                  url.searchParams.set("triumph", String(Date.now()));
                  links[j].setAttribute("href", url.href);
                  swapped = true;
                }
              }
              if (!swapped) { location.reload(); return; }
            }
          }
          var source = new EventSource(eventsUrl);
          source.addEventListener("reload", function () {
            clearOverlay();
            location.reload();
          });
          source.addEventListener("stylesheet", function (event) {
            clearOverlay();
            try { hotSwap(JSON.parse(event.data).files || []); }
            catch (ignore) { location.reload(); }
          });
          source.addEventListener("error", function (event) {
            if (!event.data) { return; }
            try { showError(JSON.parse(event.data)); }
            catch (ignore) { showError({ message: event.data, lastGood: "none", diagnostics: [] }); }
          });
        })();
        """;

    private BrowserClientScript() {
    }

    /**
     * Inline script element for HTML injection.
     *
     * @param config active browser configuration
     * @return a script element
     */
    public static String element(final BrowserConfig config) {
        return "<script id=\"" + MARKER + "\" src=\"" + config.clientPath() + "\"></script>";
    }

    /**
     * Client source with the events URL baked in.
     *
     * @param config active browser configuration
     * @return JavaScript source
     */
    public static String source(final BrowserConfig config) {
        return source(config, "");
    }

    /**
     * Client source for an application served under a servlet context path.
     *
     * @param config active browser configuration, whose path already includes the context path
     * @param contextPath servlet context path, or an empty string for the root context
     * @return JavaScript source
     */
    static String source(final BrowserConfig config, final String contextPath) {
        // One pass, so a configured path that looks like a placeholder is not replaced again.
        return PLACEHOLDER.matcher(SOURCE).replaceAll(match -> Matcher.quoteReplacement(BrowserJson.quote(
            match.group().equals("__EVENTS_URL__") ? config.eventsPath() : contextPath)));
    }

    /**
     * Inserts the client before the last {@code </body>} when the response is HTML and has not
     * already been instrumented.
     *
     * @param html response body
     * @param config active browser configuration
     * @return injected HTML, or null when injection does not apply
     */
    public static String inject(final String html, final BrowserConfig config) {
        if (html == null || html.contains(MARKER)) {
            return null;
        }
        final String closingBody = "</body>";
        for (int index = html.length() - closingBody.length(); index >= 0; index--) {
            if (html.regionMatches(true, index, closingBody, 0, closingBody.length())) {
                return html.substring(0, index) + element(config) + html.substring(index);
            }
        }
        return null;
    }
}
