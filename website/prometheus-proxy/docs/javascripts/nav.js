// The navigation's section toggles named, as buttons that say whether their section is open.
//
// A section with an index page, as Security or Dashboards, has two parts in the navigation: a link to the index page
// and, beside it, the arrow that opens the section's pages, a label for a hidden checkbox. The arrow is an icon alone,
// so Tab reached a control with no name and no role, and the section's list of pages, which the theme labels by the
// arrow, had no name either. Each arrow is a button named for its section, as "Security pages", which names the list
// too, with aria-expanded saying whether the section is open. The theme opens one with Enter; Space, which opens a
// button, does too. On a phone's width, where the top-level sections become arrows of their own, they're named the
// same way.

/* global document$ */ // The theme's bundle defines it: it emits for the first page and each one instant navigation shows

const TOGGLES = ".md-nav--primary .md-nav__container > label.md-nav__link[for]";

const checkboxOf = (toggle) => document.getElementById(toggle.htmlFor);

// The section's name, from the link to its index page beside the toggle, or empty where the theme puts none there
const sectionName = (toggle) => {
  const link = toggle.parentElement.querySelector(":scope > a");
  return link ? link.textContent.replace(/\s+/g, " ").trim() : "";
};

const showState = (toggle) => {
  const checkbox = checkboxOf(toggle);
  if (checkbox) {
    toggle.setAttribute("aria-expanded", String(checkbox.checked));
  }
};

const pressOnSpace = (event) => {
  if (event.key === " ") {
    event.preventDefault();
    event.currentTarget.click();
  }
};

const nameToggle = (toggle) => {
  const name = sectionName(toggle);
  toggle.setAttribute("role", "button");
  if (name) {
    toggle.setAttribute("aria-label", `${name} pages`);
  }
  toggle.addEventListener("keydown", pressOnSpace);
  checkboxOf(toggle)?.addEventListener("change", () => showState(toggle));
};

document$.subscribe(() => {
  for (const toggle of document.querySelectorAll(TOGGLES)) {
    if (!toggle.hasAttribute("role")) {
      nameToggle(toggle);
    }
    showState(toggle);
  }
});
