# A Glyph for Agents Shown Through the Proxy

## Intent

With `proxy.dashboard.agentScreens` on, the screens page (`/screens`) gives each connected agent a tab whose page comes
through the agent's own connection to the proxy. Next to a hand-listed agent dashboard, such a tab looks the same: the
same dot, the same name. The user, running the basics demo with agent screens on, couldn't tell which tab was which.

A relayed tab also behaves differently from a listed one:
- its dot follows the agent list, not a probe of the page;
- it isn't covered when the agent drops, and keeps showing the last state;
- it works even when the browser can't reach the agent.

So a reader should be able to tell a relayed tab at a glance, and hear it with a screen reader.

## Goals

- A relayed agent's tab, its More menu entry, and its pane's bar carry a glyph that marks it as shown through the proxy.
- The difference is in words too: a tooltip, hidden text a screen reader reads, and the frame's title.
- In a pane's picker, the relayed agents are told apart from the listed screens.

## Non-goals

- No glyph on listed screens, hand-listed agent dashboards included.
- No per-screen icons in `proxy.dashboard.screens` (an `icon` like `links[].icon`). That's a possible later feature,
  for recognising Grafana or Prometheus, not this distinction.
- No change inside a relayed agent's own page.
- No change to the demos. Switching them to agent screens, and their screenshots, is its own PR, after this one.

## Anti-goals

- A tab that moves, or a row that refits, when a dot changes: the glyph is part of the tab's one measurement.
- An agent's name inserted as markup: the script builds new tabs from text, as it does now.

## Approaches

**What marks a relayed tab:**
1. **A glyph on relayed tabs only, plus words** (picked). It costs about one character's width per relayed tab, and
   the words carry the meaning for screen readers.
2. A text prefix ("Relay: agent-east"). Rejected: the row fits one line and cuts names when tight, so a prefix of
   about seven characters on every agent tab cuts the names.
3. A glyph on every tab, one for listed screens and one for relayed. Rejected: listed screens are mixed (the proxy,
   Grafana, Prometheus, any URL), so a shared "direct" glyph only says "not relayed". It would also cost width next
   to every tab's dot.

**Which glyph** (mocked up at tab size, light and dark):
- A, two-way arrows;
- B, a hop through a box;
- C, a tunnel;
- **D, a signal** (picked by the user): remote and live.

## Design

**Which screens:** those whose id starts with `Screen.AGENT_ID_PREFIX` (`agent.<launch>`), the ones the agent list
adds. Every other screen is unchanged.

**The glyph:** D, in the 16-unit stroked style of `TabIcon`:

```
<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 16 16' fill='none' stroke='black' stroke-width='1.5'
     stroke-linecap='round' stroke-linejoin='round'>
  <circle cx='8' cy='8.5' r='1.25'/>
  <path d='M5.2 5.7a4 4 0 0 0 0 5.6M10.8 5.7a4 4 0 0 1 0 5.6M3 3.5a7 7 0 0 0 0 10M13 3.5a7 7 0 0 1 0 10'/>
</svg>
```

- **How it's drawn:** at 14px, as a CSS mask painted in `--ink-3`, and `--ink-2` on a hovered tab, as the dashboard
  tabs' icons are. Under forced colours it's painted in the system's text colour, so it doesn't vanish.
- **Where it sits:** between the status dot and the name, on the tab and on the More menu entry.
- **Why an element:** the screens page already uses a tab's `::before` for the dot and `::after` for Split's
  second-pane line, so the glyph needs an element of its own.
- **The pane's bar:** the same glyph before the agent's name.

**The words:**
- the tab's tooltip is "<name>, through the proxy";
- visually hidden text "through the proxy" follows the name, before the state word, so a screen reader hears
  "agent-east through the proxy up";
- the frame's `title` reads "<name>, through the proxy".

**The pickers:** in every pane's `<select>`, the relayed agents go in an `<optgroup label="Through the proxy">`
after the listed screens, since an `<option>` can't hold an icon.

**Both builders:**
- `ScreensHtml` renders the glyph, the words, and the optgroup for the agents connected when the page loads.
- `screens.js` does the same in `newLink`, `newPane`, and `addScreen` for an agent that connects later, built from
  text, never markup.
- The tabs are measured once with the glyph in place (`measureTabs`), so a dot changing never moves a tab.

**Checks:**
- `ScreensHtmlTest`: the markup, the words, and the optgroup.
- `AgentScreensScriptTest`: what `addScreen` builds.
- `DashboardScriptContractTest`: any class or label both Kotlin and the script spell.
- `ScreensCss`: the glyph's rule, its hover, and its forced-colours rule.
- `make js-check`, and a headless Chrome check of `/screens` with an agent connected.
- A CHANGELOG line under the 4.7.1 section's agent screens entry, a line on the docs site's screens page, and the
  dashboard rules' screens-page paragraph.

## Left to the Builder

- The glyph's class name and markup (an element with `aria-hidden`, and the hidden text beside the name).
- Where its constants live (a `ScreensHtml` constant held to `screens.js` by the contract spec, or the class alone).
- How `newPane` and `addScreen` find or make a picker's optgroup.
