const slides = [...document.querySelectorAll('article')];
const photos = document.querySelectorAll('.landscapes img');
const thumbs = document.querySelectorAll('.strip button');
const dialog = document.querySelector('dialog');
const content = document.querySelector('#content');
const heading = document.querySelector('#heading');
const number = i => String(i + 1).padStart(2, '0');
const title = i => slides[i].querySelector('h1').textContent;
let current = 0;

function show(i) {
  current = (i + slides.length) % slides.length;
  slides.forEach((slide, index) => {
    const active = index === current;
    slide.hidden = !active;
    photos[index].classList.toggle('active', active);
    thumbs[index].setAttribute('aria-pressed', String(active));
  });
  document.querySelector('#page').textContent = number(current);
  document.querySelector('progress').value = current + 1;
}

function openPanel(name, body) {
  heading.textContent = name;
  content.replaceChildren(body.cloneNode(true));
  dialog.showModal();
  dialog.scrollTop = 0;
}

document.querySelector('#prev').onclick = () => show(current - 1);
document.querySelector('#next').onclick = () => show(current + 1);
thumbs.forEach((button, i) => button.onclick = () => show(i));
document.querySelector('#about').onclick = () => openPanel('关于山外', document.querySelector('#intro').content);
document.querySelector('#read').onclick = () => openPanel(title(current), slides[current].querySelector('template').content);
document.querySelector('#index').onclick = () => {
  const list = document.createDocumentFragment();
  slides.forEach((slide, i) => {
    const item = document.createElement('button');
    item.className = 'item';
    item.append(thumbs[i].firstElementChild.cloneNode(), number(i) + '　' + title(i));
    item.dataset.index = i;
    list.append(item);
  });
  openPanel('影集', list);
};
content.onclick = event => {
  const item = event.target.closest('.item');
  if (item) {
    show(Number(item.dataset.index));
    dialog.close();
  }
};
document.querySelector('#close').onclick = () => dialog.close();
dialog.addEventListener('click', event => {
  if (event.target !== dialog) return;
  const rect = dialog.getBoundingClientRect();
  if (event.clientX < rect.left || event.clientX > rect.right ||
      event.clientY < rect.top || event.clientY > rect.bottom) dialog.close();
});

document.addEventListener('keydown', event => {
  if (dialog.open || event.altKey || event.ctrlKey || event.metaKey) return;
  if (event.key === 'ArrowLeft') show(current - 1);
  if (event.key === 'ArrowRight') show(current + 1);
});

let start;
document.addEventListener('touchstart', event => {
  start = event.touches.length === 1 && !dialog.open ? event.touches[0] : null;
}, {passive: true});
document.addEventListener('touchend', event => {
  if (!start || dialog.open) return;
  const dx = event.changedTouches[0].clientX - start.clientX;
  const dy = event.changedTouches[0].clientY - start.clientY;
  if (Math.abs(dx) > Math.max(55, Math.abs(dy) * 1.5)) show(current + (dx < 0 ? 1 : -1));
  start = null;
});
