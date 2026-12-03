package com.amz.browser.shield

/**
 * JavaScript that must execute inside the platform WebView. All policy choices
 * (which hosts, whether Shield is enabled, blocked-request decisions) come from
 * the Rust core; this file only carries the script body across the WebView
 * boundary.
 */
object ShieldScript {

    private val SAFE_HOST = Regex(
        "^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$"
    )

    private const val BODY = """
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
        })();
    """

    fun documentStart(disabledHosts: Set<String>): String {
        val safeHosts = disabledHosts
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { SAFE_HOST.matches(it) }
            .sorted()
            .joinToString(",") { "'$it'" }
        return "window.__amzShieldDisabledHosts = [$safeHosts];\n$BODY"
    }

    const val READER = """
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
}
