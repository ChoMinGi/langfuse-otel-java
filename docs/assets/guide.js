'use strict';

// Keep the installation commands readable when scripts are disabled.
const one = selector => document.querySelector(selector);
const all = selector => [...document.querySelectorAll(selector)];
const labels = document.body.dataset;

const steps = all('.steps button');
one('.hint').hidden = false;
for (const step of steps) {
  step.disabled = false;
  step.addEventListener('click', () => {
    for (const item of steps) {
      item.setAttribute('aria-pressed', String(item === step));
      document.getElementById(item.getAttribute('aria-controls')).hidden = item !== step;
    }
  });
}

const host = one('#host');
const shell = one('#shell');
function updateCommands() {
  for (const origin of all('.origin')) origin.textContent = host.value;
  one('#host-help').hidden = host.selectedIndex !== host.options.length - 1;
  for (const block of [one('#bash'), one('#powershell')]) block.hidden = block.id !== shell.value;
}
one('.controls').hidden = false;
host.addEventListener('change', updateCommands);
shell.addEventListener('change', updateCommands);
window.addEventListener('pageshow', updateCommands);
updateCommands();

for (const snippet of all('.snippet')) {
  const button = document.createElement('button');
  const code = snippet.querySelector('code');
  button.type = 'button';
  button.setAttribute('aria-live', 'polite');
  button.textContent = labels.copy;
  let timer;
  button.addEventListener('click', async () => {
    clearTimeout(timer);
    try {
      await navigator.clipboard.writeText(code.textContent);
      button.textContent = labels.copied;
    } catch {
      const range = document.createRange();
      range.selectNodeContents(code);
      const selection = window.getSelection();
      selection.removeAllRanges();
      selection.addRange(range);
      button.textContent = labels.select;
    }
    timer = setTimeout(() => { button.textContent = labels.copy; }, 2400);
  });
  snippet.querySelector('.bar').append(button);
}

const options = all('.options a');
const switcher = one('.options');
let active = options[0];
function selectGuide(link) {
  active = link;
  for (const option of options) {
    const panel = document.getElementById(option.hash.slice(1));
    panel.hidden = option !== link;
    panel.querySelector('h3').hidden = true;
    if (option === link) option.setAttribute('aria-current', 'true');
    else option.removeAttribute('aria-current');
  }
}
function followLocation() {
  const link = options.find(option => option.hash === location.hash);
  selectGuide(link || active);
  if (link) switcher.scrollIntoView({ block: 'start' });
  one('.locale').hash = location.hash;
}
for (const option of options) {
  option.addEventListener('click', event => {
    if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
    event.preventDefault();
    selectGuide(option);
    history.replaceState(null, '', option.hash);
    one('.locale').hash = option.hash;
  });
}
window.addEventListener('hashchange', followLocation);
followLocation();

const sections = all('article section');
const contents = all('aside nav a');
function highlight() {
  const current = sections.filter(section => section.getBoundingClientRect().top <= 130).pop();
  const atEnd = Math.ceil(window.scrollY + innerHeight) >= document.documentElement.scrollHeight - 2;
  const section = atEnd ? sections[sections.length - 1] : current || sections[0];
  for (const link of contents) {
    if (link.hash === '#' + section.id) link.setAttribute('aria-current', 'location');
    else link.removeAttribute('aria-current');
  }
}
window.addEventListener('scroll', highlight, { passive: true });
window.addEventListener('resize', highlight);
highlight();
