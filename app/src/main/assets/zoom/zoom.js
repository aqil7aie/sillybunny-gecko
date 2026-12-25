// Viewport zoom transferred from Lotus Hub's fixed method:
// CSS zoom does not change the layout viewport and leaves a
// void or crops the composer; meta-viewport width/initial-scale
// gives real reflow and exact fill at every factor.
//   layoutW = round((desktop ? 980 : baseW) / factor)
//   scale   = baseW / layoutW
// baseW/baseH are visualViewport size * scale (device size in
// CSS px, invariant under our own meta changes).
// Desktop keeps the desktop UA but VIEWPORT_MODE_MOBILE in the
// app, because Gecko's desktop viewport mode ignores the meta.
(function () {
    if (window.__neconyanZoom) return;
    window.__neconyanZoom = true;
    var factor = 1;
    var desktop = false;
    var applied = false;
    var lastBaseW = 0;
    var lastBaseH = 0;

    function baseSize() {
        var vv = window.visualViewport;
        if (vv && vv.width > 0 && vv.height > 0 && vv.scale > 0) {
            return { w: vv.width * vv.scale, h: vv.height * vv.scale };
        }
        return { w: window.innerWidth || 0, h: window.innerHeight || 0 };
    }

    function writeMeta(layoutW, baseW) {
        var scale = baseW / layoutW;
        var meta = document.querySelector('meta[name="viewport"]');
        if (!meta) {
            meta = document.createElement("meta");
            meta.setAttribute("name", "viewport");
            (document.head || document.documentElement).appendChild(meta);
        }
        var kept = [];
        var current = meta.getAttribute("content") || "";
        current.split(",").forEach(function (part) {
            var p = part.trim();
            if (!p) return;
            var key = p.split("=")[0].trim().toLowerCase();
            if (key === "width" || key === "initial-scale") return;
            if (key === "viewport-fit") return;
            kept.push(p);
        });
        kept.push("viewport-fit=cover");
        // Keep the page's own interactive-widget value: Neconyan
        // ships resizes-visual and handles the keyboard itself;
        // forcing resizes-content made layout and visual viewport
        // shrink together and the whole screen shook.
        var next = "width=" + layoutW + ", initial-scale=" + scale.toFixed(4) +
            (kept.length ? ", " + kept.join(", ") : "");
        // Never rewrite an identical meta: each rewrite kicks a
        // reflow, and Select2 repositions its dropdown on every
        // resize — together they shook the provider list.
        if (meta.getAttribute("content") !== next) {
            meta.setAttribute("content", next);
        }
    }

    function apply() {
        try {
            if (document.documentElement) document.documentElement.style.zoom = "";
            var base = baseSize();
            if (!base.w || !base.h) return;
            lastBaseW = base.w;
            lastBaseH = base.h;
            var layoutW = Math.max(200, Math.round(
                (desktop ? 980 : base.w) / factor));
            writeMeta(layoutW, base.w);
            applied = true;
        } catch (e) { /* zoom must never break the page */ }
    }

    var port = null;
    try { port = browser.runtime.connectNative("neconyan_zoom"); }
    catch (e) { return; }

    port.onMessage.addListener(function (msg) {
        if (!msg || msg.type !== "zoom-set") return;
        var f = msg.factor;
        if (typeof f !== "number" || !(f > 0)) return;
        factor = Math.min(2, Math.max(0.5, f));
        desktop = !!msg.desktop;
        apply();
    });

    function onResize() {
        if (!applied) return;
        var base = baseSize();
        // Width changes only (rotation, desktop toggle). Height
        // changes are the keyboard and dropdowns: reapplying the
        // meta for those resized the layout under the open
        // Select2 provider list and it shook hard, and fought
        // the keyboard resize. Zoom depends on width alone.
        if (base.w && Math.abs(base.w - lastBaseW) > 2) apply();
    }
    window.addEventListener("resize", onResize);
    if (window.visualViewport) {
        window.visualViewport.addEventListener("resize", onResize);
    }
})();
