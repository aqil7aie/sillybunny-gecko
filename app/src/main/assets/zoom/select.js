// Select bridge, transplanted from Lotus Hub (its v0.4.4 fix,
// proven on Aqil's phone): GeckoView's native ChoicePrompt for
// Neconyan's provider select shook hard in immersive mode and
// its snapshot can arrive with blank labels. This script reads
// the tapped select's real options from the live DOM and sends
// them to the app, which shows a stable native dark dialog;
// the chosen index comes back and is applied exactly as a
// native selection: selectedIndex + input/change events.
// MutationObserver work is batched (250ms) so streaming chat
// DOM churn never runs attach scans per token.
(function () {
    if (window.__neconyanSelectBridgeV1) return;
    window.__neconyanSelectBridgeV1 = true;
    var port = null;
    try { port = browser.runtime.connectNative("neconyan_select"); }
    catch (e) { return; }
    var counter = 0;
    var selects = new Map();
    function labelFor(select) {
        var aria = select.getAttribute("aria-label");
        if (aria && aria.trim()) return aria.trim();
        if (select.id) {
            var lab = document.querySelector('label[for="' + select.id + '"]');
            if (lab && lab.textContent.trim()) return lab.textContent.trim();
        }
        return select.id || "اختر من القائمة";
    }
    function readOptions(select) {
        var out = [];
        for (var i = 0; i < select.options.length; i++) {
            var o = select.options[i];
            var group = null;
            if (o.parentElement && o.parentElement.tagName === "OPTGROUP") {
                group = o.parentElement.getAttribute("label") || null;
            }
            out.push({ text: o.text || "", value: o.value || "",
                selected: !!o.selected, disabled: !!o.disabled, group: group });
        }
        return out;
    }
    function attach(select) {
        if (!select || select.tagName !== "SELECT" || select.disabled) return;
        if (select.dataset.neconyanSelectAttachedV1) return;
        select.dataset.neconyanSelectAttachedV1 = "1";
        var id = ++counter;
        selects.set(id, select);
        select.addEventListener("mousedown", function (ev) {
            if (ev.button !== 0) return;
            ev.preventDefault();
            ev.stopPropagation();
            port.postMessage({ type: "select-open", id: id,
                label: labelFor(select), options: readOptions(select),
                multiple: !!select.multiple,
                selectedIndex: select.selectedIndex });
        }, true);
    }
    port.onMessage.addListener(function (msg) {
        if (!msg || msg.type !== "select-choice") return;
        var select = selects.get(msg.id);
        if (!select) return;
        if (Array.isArray(msg.indices)) {
            var wanted = {};
            msg.indices.forEach(function (i) { wanted[i] = true; });
            for (var j = 0; j < select.options.length; j++) {
                select.options[j].selected = !!wanted[j];
            }
        } else {
            var idx = msg.index;
            if (typeof idx !== "number" || idx < 0 || idx >= select.options.length) return;
            select.selectedIndex = idx;
        }
        select.dispatchEvent(new Event("input", { bubbles: true }));
        select.dispatchEvent(new Event("change", { bubbles: true }));
    });
    function scan(root) {
        if (!root || root.nodeType !== 1) return;
        if (root.tagName === "SELECT") attach(root);
        if (root.querySelectorAll) root.querySelectorAll("select").forEach(attach);
    }
    scan(document.documentElement);
    var pending = [];
    var timer = null;
    var obs = new MutationObserver(function (mutations) {
        mutations.forEach(function (m) {
            m.addedNodes.forEach(function (n) { if (n.nodeType === 1) pending.push(n); });
        });
        if (timer || !pending.length) return;
        timer = setTimeout(function () {
            timer = null;
            var nodes = pending; pending = [];
            nodes.forEach(scan);
        }, 250);
    });
    obs.observe(document.documentElement, { childList: true, subtree: true });
})();
