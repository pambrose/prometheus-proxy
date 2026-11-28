// A code block's lines out of the Tab order, and an option in running text kept whole.
//
// The highlighter gives each line of a code block an empty link (anchor_linenums in zensical.toml), the target that
// the Select button's line ranges link to. Each was a stop for Tab with nothing to show, so tabbing past a block took
// a press for each of its lines. The links still work as targets; Tab skips them.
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
  keepOptionsWhole();
});
