// The site's Mermaid diagrams: drawn once the page's font has loaded, and opened full size with a click.
//
// The theme draws each diagram with mermaid.render into a closed shadow root as soon as Mermaid loads, which can be
// before the page's font has, on a first visit. Mermaid then sizes every label for the fallback font, and the real one,
// wider, overflows the boxes: a subgraph's title is cut short, and an edge's label runs into the box beside it. This
// script loads before the theme's bundle (overrides/main.html) and wraps mermaid.render and mermaid.initialize, the
// moment the theme's loader defines Mermaid, so that it
//   1. waits for the page's font before drawing, and
//   2. hands the theme a bindFunctions that keeps the diagram's shadow root, which the theme calls with it once the
//      diagram is on the page, and marks the diagram as a button that shows it in a dialog filling the window. A
//      diagram is an SVG, so it stays sharp at any size, and
//   3. gives the diagram its text equivalent, the accTitle and accDescr its source declares, which Mermaid writes
//      into the SVG as its title and desc. The closed shadow root hides those from a screen reader, and from
//      aria-describedby, which can't reach into one, so the button takes the title in its name, and a visually hidden
//      paragraph after it, which the button names as its description, holds the description. And
//   4. adds to the styles the theme gives Mermaid the outline of a sequence diagram's boxes, the firewall's in the
//      accent, and centers a zone's title of two lines, and
//   5. gives each edge's label, and each line of a sequence diagram's message, the ground it sits on, the page or a
//      zone, so the lines under it don't run through its letters, hands diagrams.css the diagram's own width, to which
//      it keeps the diagram's box, and the focus ring around it, and sets a title-start zone's title at the zone's
//      left edge.
// Instant navigation swaps only the page's content, so the wrapper, and the listeners below, last from page to page.
// The styles are in stylesheets/diagrams.css, which every page lists: a style this added to the head would be gone
// after one.
(() => {
  // Each drawn diagram's shadow root, by its host, the div.mermaid on the page.
  const roots = new WeakMap();

  // The font the labels are set in, loaded once for every diagram on every page.
  let fonts;
  const fontsLoaded = () =>
    (fonts ??= document.fonts
      .load(`1em ${getComputedStyle(document.body).fontFamily}`)
      .then(() => document.fonts.ready));

  // The text of the drawn SVG's title or desc, or "" for a diagram whose source declares none.
  const svgText = (root, tag) => root.querySelector(`svg > ${tag}`)?.textContent.trim() ?? "";

  // The visually hidden paragraph after the diagram that holds its description: the one a drawing before this one
  // left, or a new one.
  let descriptions = 0;
  const descriptionOf = (host) => {
    const next = host.nextElementSibling;
    if (next?.classList.contains("diagram-desc")) {
      return next;
    }
    const desc = document.createElement("p");
    descriptions += 1;
    desc.id = `diagram-desc-${descriptions}`;
    desc.className = "diagram-desc";
    host.after(desc);
    return desc;
  };

  const describe = (host, text) => {
    if (text) {
      const desc = descriptionOf(host);
      desc.textContent = text;
      host.setAttribute("aria-describedby", desc.id);
    }
  };

  // A zone's box, [x, y, width, height], and an edge label's center, [x, y], read from the SVG's own geometry, which
  // a diagram drawn while hidden, in a collapsed callout, has too. Both are in the coordinates of the group that
  // holds the zones and the labels.
  const boxOf = (rect) => [rect.x, rect.y, rect.width, rect.height].map((length) => length.baseVal.value);
  const centerOf = (label) => {
    const matrix = label.transform.baseVal.consolidate()?.matrix;
    return matrix ? [matrix.e, matrix.f] : [];
  };
  const within = (value, start, size) => value >= start && value <= start + size;
  const inside = (point, box) => [0, 1].every((axis) => within(point.at(axis), box.at(axis), box.at(axis + 2)));

  // The tint each zone lays over what's under it, as the theme fills a zone.
  const ZONE_TINT = "linear-gradient(var(--md-default-fg-color--lightest), var(--md-default-fg-color--lightest))";

  // An edge's label hides the line it sits on behind a box of the page's color (THEME_CSS), which showed as a patch
  // on a zone's gray: a label in a zone takes the zone's color instead, a tint over the page's for each zone it's in.
  const matchGrounds = (root) => {
    const zones = [...root.querySelectorAll("g.cluster > rect")].map(boxOf);
    for (const label of root.querySelectorAll("g.edgeLabel")) {
      const depth = zones.filter((box) => inside(centerOf(label), box)).length;
      const ground = label.querySelector(".labelBkg");
      if (ground && depth > 0) {
        ground.style.background = [...Array(depth).fill(ZONE_TINT), "var(--md-mermaid-label-bg-color)"].join(", ");
      }
    }
  };

  // A sequence diagram's message label sits across the lines under it, the firewall's among them, which ran through
  // its letters: each line of a label hides them behind a ground of the page's color, with the boxes' tint over it for
  // a label on a box, as an edge label in a zone does. Read from the drawn text's own box, which a diagram drawn while
  // hidden doesn't have, so its labels keep none.
  const SVG_NS = "http://www.w3.org/2000/svg";
  const PAGE_GROUND = "var(--md-mermaid-label-bg-color)";
  const BOX_TINT = "var(--md-mermaid-sequence-box-bg-color)";

  // A line's ground reaches 2px above and below it, so a label's lines share one, and 1px to either side.
  const groundArea = (text) => {
    const { x, y, width, height } = text.getBBox();
    return width > 0 ? [x - 1, y - 2, width + 2, height + 4] : null;
  };
  const overlapsOn = (a, b, axis) =>
    a.at(axis) < b.at(axis) + b.at(axis + 2) && b.at(axis) < a.at(axis) + a.at(axis + 2);
  const overlaps = (a, b) => [0, 1].every((axis) => overlapsOn(a, b, axis));

  const groundRect = (area, fill) => {
    const rect = document.createElementNS(SVG_NS, "rect");
    ["x", "y", "width", "height"].forEach((name, index) => rect.setAttribute(name, area.at(index)));
    rect.style.fill = fill;
    return rect;
  };

  const groundMessages = (root) => {
    const boxes = [...root.querySelectorAll("rect.rect")].map(boxOf);
    for (const text of root.querySelectorAll("text.messageText")) {
      const area = groundArea(text);
      if (area) {
        const fills = boxes.some((box) => overlaps(area, box)) ? [PAGE_GROUND, BOX_TINT] : [PAGE_GROUND];
        text.before(...fills.map((fill) => groundRect(area, fill)));
      }
    }
  };

  // A zone with the class title-start (`class <zone> title-start` in its diagram) has its title centered in the gap
  // just left of the edge that crosses it nearest the zone's middle, or at the zone's left edge when no edge crosses
  // it. Mermaid centers a zone's title, so an edge up the middle ran through it; trailing em spaces once pushed it
  // aside, by a width that held for one drawing only. Read and set from the SVG's own geometry, as the label grounds
  // are: an edge's path is its points, x,y pairs.
  const TITLE_INSET = 16;
  const NUMBER_PAIR = /(-?[\d.]+),(-?[\d.]+)/g;
  const topOf = (element) => element.transform.baseVal.consolidate()?.matrix.f ?? 0;
  const pointsOf = (path) =>
    [...(path.getAttribute("d") ?? "").matchAll(NUMBER_PAIR)].map((pair) => [Number(pair.at(1)), Number(pair.at(2))]);
  const spans = (y, from, to) => Math.min(from.at(1), to.at(1)) <= y && y <= Math.max(from.at(1), to.at(1));

  // The x at which [path] crosses the height [y], or nothing when it doesn't.
  const crossingAt = (path, y) => {
    const points = pointsOf(path);
    return points.find((point, index) => index > 0 && spans(y, points.at(index - 1), point))?.at(0);
  };

  const nearestTo = (middle) => (best, x) => (Math.abs(x - middle) < Math.abs(best - middle) ? x : best);

  // Where a title [width] wide starts, in a zone [box] that the edges cross at [crossings].
  const titleLeft = (box, crossings, width) => {
    const [x, , boxWidth] = box;
    const across = crossings.filter((crossing) => within(crossing, x, boxWidth));
    if (across.length === 0) {
      return x + TITLE_INSET;
    }
    const edge = across.reduce(nearestTo(x + boxWidth / 2));
    const left = Math.max(x, ...across.filter((crossing) => crossing < edge));
    return (left + edge - width) / 2;
  };

  const startTitle = (root, zone) => {
    const rect = zone.querySelector(":scope > rect");
    const title = zone.querySelector(":scope > .cluster-label");
    const label = title?.querySelector("foreignObject");
    if (rect && label) {
      const top = topOf(title);
      const band = top + label.height.baseVal.value / 2;
      const crossings = [...root.querySelectorAll(".edgePaths path")]
        .map((path) => crossingAt(path, band))
        .filter(Number.isFinite);
      const left = titleLeft(boxOf(rect), crossings, label.width.baseVal.value);
      title.setAttribute("transform", `translate(${left}, ${top})`);
    }
  };
  const startTitles = (root) =>
    root.querySelectorAll("g.cluster.title-start").forEach((zone) => startTitle(root, zone));

  const enlargeable = (root) => {
    const host = root.host;
    const title = svgText(root, "title");
    // The host fills the column, and Mermaid caps the drawing at its own width, centered in it, so the focus ring
    // traced the column around a narrower diagram: diagrams.css caps the host at the drawing's width, given here, and
    // centers it on the reading text.
    host.style.setProperty("--diagram-width", root.querySelector("svg")?.style.maxWidth ?? "");
    roots.set(host, root);
    host.dataset.title = title;
    host.tabIndex = 0;
    host.setAttribute("role", "button");
    host.setAttribute("aria-label", title ? `Show the diagram full screen: ${title}` : "Show the diagram full screen");
    host.title = "Click to see it full screen";
    describe(host, svgText(root, "desc"));
  };

  // What the site adds to the styles the theme gives Mermaid. Mermaid's own styles are inside the diagram's shadow
  // root, where no page style reaches, and it puts the theme's after them, prefixed as its own are, so a rule added
  // there wins. They're in the SVG's own style, so the enlarged copy keeps them:
  //   a sequence diagram's boxes, the two sides of the firewall, outlined as the flowcharts' zones are, where Mermaid
  //   outlined them in its theme's purple, and the inside's, the firewall, in the accent, as a flowchart's firewall
  //   zone is. A box can't take a class, so its diagram marks it with the color orange (`box orange Inside Firewall`),
  //   which Mermaid writes as the box's fill attribute, and the theme's fill, a style, overrides, and
  //   a zone's title of two lines, such as "Inside Firewall" over what runs there, centered, as a box's label is,
  //   where Mermaid set its lines flush left, and
  //   an edge label's ground, one box of the page's color behind the whole label, which matchGrounds tints for a label
  //   in a zone, where the theme set the page's color behind each line of its text and Mermaid a half-transparent
  //   gray behind the label, which showed between the lines of a label of two, and
  //   the accent's outline for what a diagram marks with a class: product, its boxes for the proxy and the agent, and
  //   firewall, the zone whose edge is the firewall, where every box is otherwise neutral (diagrams.css).
  const THEME_CSS = [
    "g rect.rect { stroke: var(--md-default-fg-color--lighter); }",
    "g rect.rect[fill=orange] { stroke: var(--md-primary-fg-color); stroke-width: 2px; }",
    ".cluster-label div { text-align: center; }",
    ".labelBkg { background: var(--md-mermaid-label-bg-color); }",
    ".node.product rect { stroke: var(--md-primary-fg-color); stroke-width: 2px; }",
    ".cluster.firewall > rect { stroke: var(--md-primary-fg-color); stroke-width: 2px; }",
    ".label .labelBkg .edgeLabel, .label .labelBkg .edgeLabel p { background: none; }",
  ].join("\n");

  const wrapInitialize = (mermaid) => {
    const initialize = mermaid.initialize.bind(mermaid);
    mermaid.initialize = (config) =>
      initialize({ ...config, themeCSS: `${config?.themeCSS ?? ""}\n${THEME_CSS}` });
  };

  // Whether [mermaid] has a render this script hasn't wrapped yet.
  const unwrapped = (mermaid) => typeof mermaid?.render === "function" && !mermaid.render.wrapped;

  const wrapMermaid = (mermaid) => {
    if (!unwrapped(mermaid)) {
      return mermaid;
    }
    wrapInitialize(mermaid);
    const render = mermaid.render.bind(mermaid);
    mermaid.render = async (...args) => {
      await fontsLoaded();
      const result = await render(...args);
      const bindFunctions = result.bindFunctions;
      result.bindFunctions = (root) => {
        enlargeable(root);
        matchGrounds(root);
        groundMessages(root);
        startTitles(root);
        bindFunctions?.(root);
      };
      return result;
    };
    mermaid.render.wrapped = true;
    return mermaid;
  };

  // The theme loads Mermaid only on a page with a diagram, and the script it loads assigns window.mermaid, so catch the
  // assignment. Mermaid isn't defined yet when this runs, which the theme's loader checks for.
  let mermaid;
  Object.defineProperty(window, "mermaid", {
    configurable: true,
    get: () => mermaid,
    set: (value) => {
      mermaid = wrapMermaid(value);
    },
  });

  // One dialog for every diagram, made on the first click. The diagram goes in a shadow root of its own, as the theme's
  // does, so the page's styles don't reach its labels, and its ids, which its own styles select, stay unique.
  let dialog;
  const zoomDialog = () => {
    if (dialog) {
      return dialog;
    }
    dialog = document.createElement("dialog");
    dialog.className = "diagram-zoom";
    dialog.setAttribute("aria-label", "Diagram");
    const close = document.createElement("button");
    close.type = "button";
    close.setAttribute("aria-label", "Close");
    close.textContent = "×";
    const view = document.createElement("div");
    view.className = "diagram-zoom-view";
    view.attachShadow({ mode: "open" });
    dialog.append(close, view);
    // Anywhere closes it, as the screenshots' lightbox does; Escape does too, as for any dialog.
    dialog.addEventListener("click", () => dialog.close());
    document.body.append(dialog);
    return dialog;
  };

  // The copy fills the view, keeping its proportions, so the whole diagram shows at once, as large as the window
  // allows: a tall one smaller than on the page, which shows it at full size already. A diagram that couldn't show
  // whole at its page size was drawn at up to twice it, and the dialog scrolled, showing only a slice at a time.
  const sizeCopy = (copy) => {
    copy.style.display = "block";
    copy.style.margin = "0 auto";
    copy.style.width = "100%";
    copy.style.height = "100%";
  };

  const enlarge = (host) => {
    const svg = roots.get(host)?.querySelector("svg");
    if (!svg) {
      return;
    }
    const zoom = zoomDialog();
    const view = zoom.querySelector(".diagram-zoom-view");
    zoom.setAttribute("aria-label", host.dataset.title || "Diagram");
    zoom.showModal();
    // Mermaid caps the SVG at its natural width, which the copy sets aside for the size the view gives it.
    const copy = svg.cloneNode(true);
    copy.removeAttribute("style");
    sizeCopy(copy);
    view.shadowRoot.replaceChildren(copy);
  };

  const diagramOf = (target) => target?.closest?.(".md-typeset div.mermaid[role=button]");

  // The keys that press a button.
  const presses = (event) => event.key === "Enter" || event.key === " ";

  document.addEventListener("click", (event) => {
    const host = diagramOf(event.target);
    if (host) {
      enlarge(host);
    }
  });
  document.addEventListener("keydown", (event) => {
    const host = diagramOf(event.target);
    if (host && presses(event)) {
      event.preventDefault();
      enlarge(host);
    }
  });
})();
