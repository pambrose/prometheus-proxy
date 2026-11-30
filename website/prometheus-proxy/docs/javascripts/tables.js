// The reference tables' identifiers break only where they divide: after a dot, an underscore, or a slash.
//
// A table's flags, config keys, and environment variables (--agent_port, proxy.admin.debugEnabled, PROXY_CONFIG) are
// long single words, and the CLI Reference's columns of them don't fit the page's column. The theme broke them at
// any letter to fit, as --agent_por|t or proxy.admin.enabl|ed; held on one line instead, they squeezed each table's
// description column to a word wide. This splits each word of a table's code after each dot, underscore, and slash
// that a letter or digit follows, holds each piece on one line (stylesheets/extra.css), and puts a break opportunity, a
// <wbr>, between the pieces, so a key wraps as proxy.admin. / debugEnabled, and a flag never after its dashes, as
// --conf, - / c. The spaces between words still break. A <wbr> adds no character, so copied text is unchanged.
//
// It also marks each reference table by its kind, for extra.css's layout of it, and labels each of its cells with its
// column's header, for a phone's, which stacks each row (KINDS below).

/* global document$ */ // The theme's bundle defines it: it emits for the first page and each one instant navigation shows

// A word of code's pieces, split after each dot, underscore, and slash that a letter or digit follows
const pieces = (word) => word.split(/(?<=[._/])(?=[A-Za-z0-9])/);

// A word of code as its pieces, each held on one line, with a break opportunity between each two
const breakableWord = (word) => {
  const fragment = document.createDocumentFragment();
  pieces(word).forEach((piece, i) => {
    if (i > 0) {
      fragment.append(document.createElement("wbr"));
    }
    const span = document.createElement("span");
    span.className = "md-table-key";
    span.textContent = piece;
    fragment.append(span);
  });
  return fragment;
};

// A text node of code, its words made breakable, and the spaces between them left as they are
const makeBreakable = (text) => {
  const fragment = document.createDocumentFragment();
  for (const word of text.data.split(/(\s+)/)) {
    fragment.append(word.trim() ? breakableWord(word) : word);
  }
  text.replaceWith(fragment);
};

// An element's text nodes, all found before any is replaced
const textNodes = (element) => {
  const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT);
  const nodes = [];
  while (walker.nextNode()) {
    nodes.push(walker.currentNode);
  }
  return nodes;
};

// The reference tables, by their header row's first two cells: the CLI Reference's options and a configuration page's
// settings, which stylesheets/extra.css lays out at a desktop's width, and, in the theme's layout there, other keys a
// config takes (the Spring Boot Starter's properties, the Ktor Plugin's keys, an endpoint's or a filter's fields), a
// setting's names in each place it's set (an embedded agent's, TLS's), and the embedded API's members. On a phone,
// where their identifiers ran a table to half again the column's width and its descriptions off the screen, extra.css
// stacks each of their rows. A table's class would take it out of the theme's table styles, which select a table with
// none, so the kind is a data attribute.
const KINDS = new Map([
  ["CLI Option / Env Var|Property", "options"],
  ["Setting / CLI Option / Env Var|Default", "settings"],
  ["Setting|Default", "settings"],
  ["Property|Default", "keys"],
  ["Key|Default", "keys"],
  ["Config key|Default", "keys"],
  ["Parameter|Default", "keys"],
  ["Field|Required", "keys"],
  ["Setting|Builder", "names"],
  ["File setting|PEM setting", "names"],
  ["Builder method|Sets", "members"],
  ["EmbeddedAgentConfig member|Type", "members"],
  ["Member|Type", "members"],
  ["Parameter|Type", "members"],
]);

const headers = (table) => [...table.querySelectorAll("thead th")].map((th) => th.textContent.trim());

const kindOf = (table) => KINDS.get(headers(table).slice(0, 2).join("|"));

// Each cell labeled with its column's header, which a stacked row shows before each cell's text but its first's
// (extra.css)
const labelCells = (table) => {
  const labels = headers(table);
  for (const row of table.querySelectorAll("tbody tr")) {
    [...row.cells].forEach((cell, i) => {
      cell.dataset.label = labels.at(i) ?? "";
    });
  }
};

// A table's roles, stated: a stacked table displays its parts as blocks, which takes a table's semantics from it in
// some browsers, so a screen reader would read its rows as lines of text, with no column header for a cell. A header
// cell keeps its own: the theme's sortable tables' styles select th[role=columnheader], and gave each one a sort icon.
const ROLES = new Map([
  ["TABLE", "table"],
  ["THEAD", "rowgroup"],
  ["TBODY", "rowgroup"],
  ["TR", "row"],
  ["TD", "cell"],
]);

const keepRoles = (table) => {
  for (const element of [table, ...table.querySelectorAll("thead, tbody, tr, td")]) {
    element.setAttribute("role", ROLES.get(element.tagName));
  }
};

const markTable = (table) => {
  const kind = kindOf(table);
  if (kind) {
    table.dataset.kind = kind;
    labelCells(table);
    keepRoles(table);
  }
};

document$.subscribe(() => {
  for (const code of document.querySelectorAll(".md-typeset table:not([class]) code:not([data-breaks])")) {
    code.dataset.breaks = "";
    textNodes(code).forEach(makeBreakable);
  }
  document.querySelectorAll(".md-typeset table:not([class]):not([data-kind])").forEach(markTable);
});
