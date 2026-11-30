// A code block's lines out of the Tab order and the accessibility tree, its buttons named, their bar no landmark, and
// an option in running text kept whole.
//
// The highlighter gives each line of a code block an empty link (anchor_linenums in zensical.toml), the target that
// the Select button's line ranges link to. Each was a stop for Tab with nothing to show, so tabbing past a block took
// a press for each of its lines, and a screen reader's list of links held one with no name for each line, over a
// hundred on the Quick Start. The links still work as targets; Tab skips them, and assistive technology doesn't see
// them.
//
// A code block's Copy and Select buttons are icons, named only by their title, which the theme takes away as it shows
// its tooltip for the button, on hover or focus, and points the button at the tooltip with aria-describedby. A
// description isn't a name, so a screen reader announced a focused button as a button and no more. Each takes its
// title's words as its name, which the tooltip still shows. The theme puts the buttons in a nav, a landmark, so a
// screen reader's list of landmarks held an unnamed navigation for each code block, ten on the Quick Start. They're a
// block's tools, not the page's navigation, so the bar keeps its buttons and drops the landmark.
//
// A line of text could break after the dashes of an option in it, as `--restart unless-stopped`, and leave them alone
// at its end. An option, inline code that starts with a dash, short enough to fit on a phone's line, takes pp-flag,
// which extra.css keeps on one line; a longer one still wraps.

/* global document$ */ // The theme's bundle defines it: it emits for the first page and each one instant navigation shows

const OPTION = /^--?[A-Za-z]/;
const OPTION_MAX_LENGTH = 32;

const untabLines = () => {
  for (const anchor of document.querySelectorAll(".md-typeset pre a[id^='__codelineno-']")) {
    anchor.tabIndex = -1;
    anchor.setAttribute("aria-hidden", "true");
  }
};

// The theme's titles for a code block's buttons, by each button's data-md-type
const BUTTON_NAMES = new Map([
  ["copy", "Copy to clipboard"],
  ["select", "Toggle line selection"],
]);

const nameButtons = () => {
  for (const button of document.querySelectorAll(".md-typeset .md-code__button:not([aria-label])")) {
    const name = BUTTON_NAMES.get(button.dataset.mdType);
    if (name) {
      button.setAttribute("aria-label", name);
    }
  }
};

const unmarkButtonBars = () => {
  for (const bar of document.querySelectorAll(".md-typeset nav.md-code__nav:not([role])")) {
    bar.setAttribute("role", "none");
  }
};

const isOption = (text) => OPTION.test(text) && text.length <= OPTION_MAX_LENGTH;

const keepOptionsWhole = () => {
  for (const code of document.querySelectorAll(".md-typeset :not(pre) > code")) {
    code.classList.toggle("pp-flag", isOption(code.textContent));
  }
};

document$.subscribe(() => {
  untabLines();
  nameButtons();
  unmarkButtonBars();
  keepOptionsWhole();
});
