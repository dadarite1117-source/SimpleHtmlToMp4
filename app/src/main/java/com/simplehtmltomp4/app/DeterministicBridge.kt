package com.simplehtmltomp4.app

/**
 * Injects a lightweight deterministic timing and inspection shim into user-supplied HTML.
 *
 * The shim supports:
 *  - Standard user interface: window.renderAt(timeSeconds)
 *  - CSS animations (animation-duration + animation-delay) & Web Animations API
 *  - SVG SMIL animations (<animate>, <animateTransform>, <set>, etc.)
 *  - GSAP timelines (if present on window.gsap)
 *  - Intercepted requestAnimationFrame / performance.now() / Date.now() virtual clock
 *  - Automatic duration & aspect ratio detection
 *  - Asset readiness checks (fonts & images)
 */
object DeterministicBridge {

    private const val SHIM_SCRIPT = """
<script data-simple-html-to-mp4="true">
(function() {
  if (window.__SH2M_INSTALLED__) return;
  window.__SH2M_INSTALLED__ = true;

  var nativeRAF = window.requestAnimationFrame.bind(window);
  var nativeCancelRAF = window.cancelAnimationFrame.bind(window);
  var nativePerfNow = (window.performance && window.performance.now)
      ? window.performance.now.bind(window.performance)
      : function() { return Date.now(); };
  var nativeDateNow = Date.now.bind(Date);

  var deterministicMode = false;
  var virtualTimeMs = 0;
  var rafQueue = [];
  var nextRafId = 1;
  var startWallMs = nativePerfNow();
  var usedRaf = false;
  var errors = [];

  window.addEventListener('error', function(e) {
    errors.push(e.message || 'Unknown JavaScript error');
  });

  // Override requestAnimationFrame so export can step frames deterministically
  window.requestAnimationFrame = function(cb) {
    usedRaf = true;
    if (deterministicMode) {
      var id = nextRafId++;
      rafQueue.push({ id: id, cb: cb });
      return id;
    }
    return nativeRAF(cb);
  };

  window.cancelAnimationFrame = function(id) {
    if (deterministicMode) {
      rafQueue = rafQueue.filter(function(item) { return item.id !== id; });
      return;
    }
    return nativeCancelRAF(id);
  };

  if (window.performance) {
    window.performance.now = function() {
      return deterministicMode ? virtualTimeMs : (nativePerfNow() - startWallMs);
    };
  }

  Date.now = function() {
    return deterministicMode ? Math.floor(virtualTimeMs) : nativeDateNow();
  };

  function parseCssTimeToSeconds(str) {
    if (!str) return 0;
    var s = str.trim().toLowerCase();
    if (s.endsWith('ms')) {
      var v = parseFloat(s.slice(0, -2));
      return isNaN(v) ? 0 : v / 1000;
    }
    if (s.endsWith('s')) {
      var v2 = parseFloat(s.slice(0, -1));
      return isNaN(v2) ? 0 : v2;
    }
    var v3 = parseFloat(s);
    return isNaN(v3) ? 0 : v3;
  }

  function detectCssDuration() {
    var maxSec = 0;
    var els = document.querySelectorAll('*');
    for (var i = 0; i < els.length; i++) {
      var st;
      try { st = window.getComputedStyle(els[i]); } catch (e) { continue; }
      var durStr = st.animationDuration || '';
      var delayStr = st.animationDelay || '';
      var iterStr = st.animationIterationCount || '1';
      if (!durStr || durStr === '0s') continue;

      var durs = durStr.split(',');
      var delays = delayStr.split(',');
      var iters = iterStr.split(',');
      for (var j = 0; j < durs.length; j++) {
        var d = parseCssTimeToSeconds(durs[j]);
        var dl = parseCssTimeToSeconds(delays[j] || delays[0] || '0s');
        var itRaw = (iters[j] || iters[0] || '1').trim().toLowerCase();
        var it = (itRaw === 'infinite') ? 0 : parseFloat(itRaw);
        if (d > 0 && it > 0) {
          var total = dl + (d * it);
          if (total > maxSec) maxSec = total;
        }
      }
    }
    return maxSec;
  }

  function detectWebAnimationsDuration() {
    var maxSec = 0;
    if (!document.getAnimations) return 0;
    try {
      var anims = document.getAnimations({ subtree: true });
      for (var i = 0; i < anims.length; i++) {
        var eff = anims[i].effect;
        if (!eff || !eff.getComputedTiming) continue;
        var timing = eff.getComputedTiming();
        if (timing && isFinite(timing.endTime) && timing.endTime > 0) {
          var sec = timing.endTime / 1000;
          if (sec > maxSec) maxSec = sec;
        }
      }
    } catch (e) {}
    return maxSec;
  }

  function detectSvgDuration() {
    var maxSec = 0;
    var nodes = document.querySelectorAll('animate, animateTransform, animateMotion, animateColor, set');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var dur = parseCssTimeToSeconds(el.getAttribute('dur') || '0');
      var beginRaw = el.getAttribute('begin') || '0';
      var begin = parseCssTimeToSeconds(beginRaw.split(';')[0] || '0');
      var rep = (el.getAttribute('repeatCount') || '1').toLowerCase();
      if (dur > 0 && rep !== 'indefinite') {
        var count = parseFloat(rep);
        if (isNaN(count) || count <= 0) count = 1;
        var total = begin + dur * count;
        if (total > maxSec) maxSec = total;
      }
    }
    return maxSec;
  }

  function detectGsapDuration() {
    try {
      if (window.gsap && window.gsap.globalTimeline && typeof window.gsap.globalTimeline.duration === 'function') {
        var d = window.gsap.globalTimeline.duration();
        if (isFinite(d) && d > 0) return d;
      }
    } catch (e) {}
    return 0;
  }

  function detectAspectRatio() {
    var meta = document.querySelector('meta[name="aspect-ratio"]');
    if (meta && meta.content) {
      var c = meta.content.trim();
      if (c === '9:16' || c === '1:1' || c === '16:9') return c;
    }
    var w = 0, h = 0;
    var root = document.querySelector('[data-width][data-height]');
    if (root) {
      w = parseFloat(root.getAttribute('data-width')) || 0;
      h = parseFloat(root.getAttribute('data-height')) || 0;
    }
    if (!w || !h) {
      var canvas = document.querySelector('canvas');
      if (canvas && canvas.width > 0 && canvas.height > 0) {
        w = canvas.width; h = canvas.height;
      }
    }
    if (!w || !h) {
      var svg = document.querySelector('svg');
      if (svg) {
        var vb = svg.getAttribute('viewBox');
        if (vb) {
          var parts = vb.trim().split(/[\s,]+/);
          if (parts.length === 4) {
            w = parseFloat(parts[2]) || 0;
            h = parseFloat(parts[3]) || 0;
          }
        }
      }
    }
    if (w > 0 && h > 0) {
      var ratio = w / h;
      if (Math.abs(ratio - 1.0) < 0.15) return '1:1';
      if (ratio < 0.8) return '9:16';
      return '16:9';
    }
    return '16:9';
  }

  window.__SH2M_inspect = function() {
    var explicitDur = 0;
    if (typeof window.animationDuration === 'number' && isFinite(window.animationDuration) && window.animationDuration > 0) {
      explicitDur = window.animationDuration;
    } else if (typeof window.DURATION === 'number' && isFinite(window.DURATION) && window.DURATION > 0) {
      explicitDur = window.DURATION;
    } else if (typeof window.__animationDuration === 'number' && isFinite(window.__animationDuration) && window.__animationDuration > 0) {
      explicitDur = window.__animationDuration;
    }

    var cssDur = detectCssDuration();
    var waapiDur = detectWebAnimationsDuration();
    var svgDur = detectSvgDuration();
    var gsapDur = detectGsapDuration();

    var detected = Math.max(explicitDur, cssDur, waapiDur, svgDur, gsapDur);
    var hasRenderAt = (typeof window.renderAt === 'function');
    var aspect = detectAspectRatio();
    var source = 'none';
    if (explicitDur > 0 && explicitDur === detected) source = 'JS explicit duration';
    else if (gsapDur > 0 && gsapDur === detected) source = 'GSAP timeline';
    else if (waapiDur > 0 && waapiDur === detected) source = 'Web Animations API';
    else if (cssDur > 0 && cssDur === detected) source = 'CSS animations';
    else if (svgDur > 0 && svgDur === detected) source = 'SVG animation';

    return JSON.stringify({
      duration: detected > 0 ? Math.round(detected * 100) / 100 : 0,
      source: source,
      aspectRatio: aspect,
      hasRenderAt: hasRenderAt,
      usedRaf: usedRaf,
      errors: errors
    });
  };

  window.__SH2M_resetToZero = function() {
    deterministicMode = true;
    virtualTimeMs = 0;
    try {
      if (document.getAnimations) {
        document.getAnimations({ subtree: true }).forEach(function(a) {
          a.pause();
          a.currentTime = 0;
        });
      }
    } catch (e) {}
    try {
      var svgs = document.querySelectorAll('svg');
      for (var i = 0; i < svgs.length; i++) {
        if (typeof svgs[i].pauseAnimations === 'function') svgs[i].pauseAnimations();
        if (typeof svgs[i].setCurrentTime === 'function') svgs[i].setCurrentTime(0);
      }
    } catch (e) {}
    try {
      if (window.gsap && window.gsap.globalTimeline) {
        window.gsap.globalTimeline.pause(0);
      }
    } catch (e) {}
    if (typeof window.renderAt === 'function') {
      try { window.renderAt(0); } catch (e) { errors.push(e.message); }
    }
    return 'ok';
  };

  window.__SH2M_renderAt = function(timeSeconds) {
    deterministicMode = true;
    virtualTimeMs = timeSeconds * 1000;

    if (typeof window.renderAt === 'function') {
      try { window.renderAt(timeSeconds); } catch (e) { errors.push(e.message); }
    }

    try {
      if (document.getAnimations) {
        document.getAnimations({ subtree: true }).forEach(function(a) {
          try {
            a.pause();
            a.currentTime = virtualTimeMs;
          } catch (e) {}
        });
      }
    } catch (e) {}

    try {
      var svgs = document.querySelectorAll('svg');
      for (var i = 0; i < svgs.length; i++) {
        if (typeof svgs[i].setCurrentTime === 'function') {
          svgs[i].setCurrentTime(timeSeconds);
        }
      }
    } catch (e) {}

    try {
      if (window.gsap && window.gsap.globalTimeline) {
        window.gsap.globalTimeline.pause(timeSeconds, true);
      }
    } catch (e) {}

    // Flush queued requestAnimationFrame callbacks deterministically
    if (rafQueue.length > 0) {
      var queue = rafQueue.slice();
      rafQueue = [];
      for (var k = 0; k < queue.length; k++) {
        try { queue[k].cb(virtualTimeMs); } catch (e) { errors.push(e.message); }
      }
    }
    return 'ok';
  };

  window.__SH2M_areAssetsReady = function() {
    var imgs = document.querySelectorAll('img');
    for (var i = 0; i < imgs.length; i++) {
      if (!imgs[i].complete) return false;
    }
    return document.readyState === 'complete';
  };
})();
</script>
"""

    /**
     * Injects the deterministic shim right after `<head>` (or prepends it if no `<head>` exists).
     */
    fun wrapHtml(rawHtml: String): String {
        val trimmed = rawHtml.trim()
        if (trimmed.isEmpty()) return ""
        val headRegex = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
        val match = headRegex.find(trimmed)
        return if (match != null) {
            val insertPos = match.range.last + 1
            trimmed.substring(0, insertPos) + "\n" + SHIM_SCRIPT + "\n" + trimmed.substring(insertPos)
        } else {
            val htmlRegex = Regex("<html[^>]*>", RegexOption.IGNORE_CASE)
            val htmlMatch = htmlRegex.find(trimmed)
            if (htmlMatch != null) {
                val insertPos = htmlMatch.range.last + 1
                trimmed.substring(0, insertPos) + "\n<head>$SHIM_SCRIPT</head>\n" + trimmed.substring(insertPos)
            } else {
                "<!DOCTYPE html><html><head><meta charset=\"utf-8\">$SHIM_SCRIPT</head><body>$trimmed</body></html>"
            }
        }
    }
}
