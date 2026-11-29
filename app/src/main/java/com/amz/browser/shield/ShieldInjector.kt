package com.amz.browser.shield

import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.WeakHashMap

object ShieldInjector {

    // TODO: Video-platform scriptlets (e.g. YouTube) require dedicated continually maintained
    // scriptlet rules and are intentionally out of scope for v1.

    private val handlers = WeakHashMap<WebView, ScriptHandler>()

    // Hosts are compared against location.hostname. Only allow the exact syntax
    // a DNS host can have so the value can be embedded in JavaScript safely.
    private val SAFE_HOST = Regex(
        "^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$"
    )

    private const val DOCUMENT_START_SCRIPT = """
        (function() {
          var disabledHosts = window.__amzShieldDisabledHosts || [];
          if (Array.prototype.indexOf.call(disabledHosts, location.hostname) !== -1) return;
          if (window.__amzShieldInstalled) return;
          window.__amzShieldInstalled = true;

          var origOpen = window.open;
          window.open = function() {
            if (!navigator.userActivation || !navigator.userActivation.isActive) {
              return null;
            }
            return origOpen.apply(window, arguments);
          };

          var style = document.createElement('style');
          style.textContent = [
            'ins.adsbygoogle, [id*="google_ads"], [id^="div-gpt-ad"],',
            'iframe[src*="doubleclick"], iframe[src*="googlesyndication"],',
            '.ad-banner, .sponsored-ad, .ad-slot, [data-ad-slot],',
            '#onetrust-consent-sdk, #CybotCookiebotDialog, .cookie-banner, .fc-consent-root {',
            '  display: none !important; visibility: hidden !important; pointer-events: none !important;',
            '}'
          ].join('\n');
          (document.head || document.documentElement).appendChild(style);

          var interacted = false;
          ['pointerdown', 'keydown'].forEach(function(evt) {
            window.addEventListener(evt, function() { interacted = true; }, { passive: true });
          });

          // The broad overlay remover stays off until the Batch C flicker
          // verification. When enabled it only removes large fixed/sticky layers
          // that actually contain ad markers, and never touches consent, login,
          // checkout, dialog, navigation, header or player surfaces.
          var SWEEP_ENABLED = false;
          function sweepOverlays() {
            if (!SWEEP_ENABLED || interacted) return;
            var vw = window.innerWidth || 1;
            var vh = window.innerHeight || 1;
            var area = vw * vh;
            var adMarker = 'iframe[src*="doubleclick"], iframe[src*="googlesyndication"], ' +
              'iframe[src*="googleadservices"], ins.adsbygoogle, [data-ad-slot]';
            var nodes = document.querySelectorAll('div, section, aside');
            for (var i = 0; i < nodes.length; i++) {
              var el = nodes[i];
              if (!el.querySelector(adMarker)) continue;
              var cs = window.getComputedStyle(el);
              if (cs.position !== 'fixed' && cs.position !== 'sticky') continue;
              var z = parseInt(cs.zIndex, 10) || 0;
              if (z < 900) continue;
              var id = (el.id || '').toLowerCase();
              var cls = typeof el.className === 'string' ? el.className.toLowerCase() : '';
              if (/consent|cookie|login|paywall|checkout|dialog|modal|menu|nav|header|player|video/.test(id + ' ' + cls)) {
                continue;
              }
              var rect = el.getBoundingClientRect();
              if ((rect.width * rect.height) / area > 0.60) {
                el.remove();
                if (document.body && document.body.style.overflow === 'hidden') {
                  document.body.style.overflow = '';
                }
                if (document.documentElement.style.overflow === 'hidden') {
                  document.documentElement.style.overflow = '';
                }
              }
            }
          }

          if (SWEEP_ENABLED) {
            var observer = new MutationObserver(sweepOverlays);
            observer.observe(document.documentElement, { childList: true, subtree: true });
          }
        })();
    """

    const val READER_MODE_SCRIPT = """
        (function() {
          if (window.__amzReaderBackup) {
            document.body.innerHTML = window.__amzReaderBackup;
            window.__amzReaderBackup = null;
            return 'restored';
          }
          var candidates = Array.from(document.querySelectorAll('article, main, section, div'));
          var best = document.body;
          var bestScore = 0;
          candidates.forEach(function(el) {
            var pCount = el.querySelectorAll('p').length;
            var textLen = (el.innerText || '').trim().length;
            var score = textLen + pCount * 120;
            if (score > bestScore && textLen > 240) {
              bestScore = score;
              best = el;
            }
          });
          var title = document.title || '';
          var paragraphs = Array.from(best.querySelectorAll('p, h1, h2, h3'))
            .map(function(n) { return n.outerHTML; })
            .join('');
          window.__amzReaderBackup = document.body.innerHTML;
          document.body.innerHTML =
            '<article style="max-width:680px;margin:48px auto 160px;padding:0 20px;' +
            'font-family:Georgia,serif;font-size:19px;line-height:1.75;">' +
            '<h1 style="font-size:28px;line-height:1.25;margin-bottom:20px;">' + title + '</h1>' +
            paragraphs + '</article>';
          return 'enabled';
        })();
    """

    /**
     * Removes any prior handler before installing the current script. Calling
     * this on a settings change never reloads or recreates the WebView.
     */
    fun attachDocumentStartShield(
        webView: WebView,
        enabled: Boolean,
        disabledHosts: Set<String> = emptySet()
    ): ScriptHandler? {
        handlers.remove(webView)?.let { previous ->
            runCatching { previous.remove() }
        }
        if (!enabled || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return null
        }
        val safeHosts = disabledHosts
            .filter { SAFE_HOST.matches(it) }
            .sorted()
            .joinToString(",") { "'$it'" }
        val script = "window.__amzShieldDisabledHosts = [$safeHosts];\n$DOCUMENT_START_SCRIPT"
        val handler = runCatching {
            WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))
        }.getOrNull()
        if (handler != null) handlers[webView] = handler
        return handler
    }

    fun detachDocumentStartShield(webView: WebView) {
        handlers.remove(webView)?.let { runCatching { it.remove() } }
    }
}
