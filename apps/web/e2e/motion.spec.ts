import { expect, test, type Locator, type Page } from '@playwright/test';
import { mockSync } from './sync-mock';
import { fakeMicrophone } from './voice-mock';

/* DS-002: живые элементы — жесты, бросок, отмена жеста, настройки ощущений, плавность кадров */

/** Протащить мышью от центра элемента на dx; escape — нажать Escape посреди жеста. */
async function dragBy(
  page: Page,
  el: Locator,
  dx: number,
  o: { from?: number; escape?: boolean } = {},
) {
  await el.scrollIntoViewIfNeeded();
  const box = (await el.boundingBox())!;
  const x = box.x + (o.from ?? box.width / 2);
  const y = box.y + box.height / 2;
  await page.mouse.move(x, y);
  await page.mouse.down();
  for (let i = 1; i <= 8; i++) await page.mouse.move(x + (dx * i) / 8, y);
  if (o.escape) await page.keyboard.press('Escape');
  await page.mouse.up();
}

test('переключатель можно протащить, а Escape посреди жеста возвращает ручку', async ({ page }) => {
  await page.goto('/design');
  const sw = page.getByRole('switch', { name: 'Пример переключателя' });
  await expect(sw).toHaveAttribute('aria-checked', 'false');
  await dragBy(page, sw, 30, { from: 14, escape: true });
  await expect(sw).toHaveAttribute('aria-checked', 'false');
  await dragBy(page, sw, 30, { from: 14 });
  await expect(sw).toHaveAttribute('aria-checked', 'true');
  await sw.click();
  await expect(sw).toHaveAttribute('aria-checked', 'false');
});

test('подложку сегментов можно перетащить к дальнему пункту, Escape — отмена', async ({ page }) => {
  await page.goto('/design');
  const group = page.getByRole('radiogroup', { name: 'Раздел' });
  const first = group.getByRole('radio', { name: 'Сегодня' });
  const docs = group.getByRole('radio', { name: 'Docs' });
  const fb = (await first.boundingBox())!;
  const db = (await docs.boundingBox())!;
  const dx = db.x + db.width / 2 - (fb.x + fb.width / 2);
  await dragBy(page, first, dx, { escape: true });
  await expect(first).toHaveAttribute('aria-checked', 'true');
  await dragBy(page, first, dx);
  await expect(docs).toHaveAttribute('aria-checked', 'true');
  // тап по дальнему пункту и в другой ряд
  const rows = page.getByRole('radiogroup', { name: 'Модуль' });
  await rows.getByRole('radio', { name: 'Деньги' }).click();
  await expect(rows.getByRole('radio', { name: 'Деньги' })).toHaveAttribute('aria-checked', 'true');
});

test('характер элемента выбирается и запоминается', async ({ page }) => {
  await page.goto('/design');
  const pick = page
    .getByRole('radiogroup', { name: 'Характер: Кнопка' })
    .getByRole('radio', { name: 'Собранный' });
  await pick.click();
  await page.reload();
  await expect(pick).toHaveAttribute('aria-checked', 'true');
});

/* Прокрутка настроек сдвигала форму, размер и живость: теперь они закреплены, пока не попросят (D-1231). */
test('ползунки вида закреплены, «По умолчанию» возвращает задуманное', async ({ page }) => {
  await page.addInitScript(() => {
    if (!localStorage.getItem('qubite.look.v1'))
      localStorage.setItem('qubite.look.v1', JSON.stringify({ round: 20, size: 110, tempo: 130 }));
  });
  await page.goto('/settings');
  const [shape, size, tempo] = ['Форма точки', 'Размер точки', 'Живость'].map((name) =>
    page.getByRole('slider', { name }),
  );
  for (const one of [shape!, size!, tempo!]) await expect(one).toBeDisabled();
  await shape!.scrollIntoViewIfNeeded();
  const box = (await shape!.boundingBox())!;
  await page.mouse.click(box.x + box.width * 0.9, box.y + box.height / 2);
  await expect(shape!).toHaveValue('20');
  const back = page.getByRole('button', { name: 'По умолчанию' });
  await back.click();
  await expect(shape!).toHaveValue('50');
  await expect(size!).toHaveValue('95');
  await expect(tempo!).toHaveValue('100');
  await expect(back).toBeDisabled();
  await page.getByRole('switch', { name: 'Закрепить ползунки' }).click();
  await shape!.fill('30');
  await page.reload();
  await expect(shape!).toBeEnabled();
  await expect(shape!).toHaveValue('30');
});

test('настройки движения: живость, облегчённый режим, меньше движения', async ({ page }) => {
  await page.goto('/settings');
  const tempo = page.getByRole('slider', { name: 'Живость' });
  await page.getByRole('switch', { name: 'Закрепить ползунки' }).click();
  await tempo.fill('130');
  await expect(page.getByText('130%')).toBeVisible();
  await page.getByRole('switch', { name: 'Облегчённый режим' }).click();
  await expect(page.locator('html')).toHaveAttribute('data-lite', '');
  await page
    .getByRole('radiogroup', { name: 'Меньше движения' })
    .getByRole('radio', { name: 'Да' })
    .click();
  await expect(page.locator('html')).toHaveAttribute('data-motion', 'less');
  await page.reload();
  await expect(tempo).toHaveValue('130');
  await expect(page.locator('html')).toHaveAttribute('data-lite', '');
  await expect(page.locator('html')).toHaveAttribute('data-motion', 'less');
});

test('капля: нажатие в любом месте доли раздела переключает раздел', async ({ page }) => {
  test.skip((page.viewportSize()?.width ?? 1280) >= 900, 'капля — только на телефоне');
  await page.setViewportSize({ width: 820, height: 780 });
  await page.goto('/today');
  const dock = page.getByRole('navigation', { name: 'Разделы' });
  const planner = dock.getByRole('button', { name: 'Planner' });
  const pb = (await planner.boundingBox())!;
  const slot = await dock.evaluate((el) => parseFloat(el.style.getPropertyValue('--q-slot')));
  // не по иконке, а у края доли Planner
  await page.mouse.click(pb.x + pb.width / 2 + slot * 0.45, pb.y + pb.height / 2);
  await expect(page).toHaveURL(/\/planner$/);
});

test('подсказка Прото уходит плавно, дела ниже доезжают на место', async ({ page }) => {
  // подсказка есть, только когда на сегодня есть несделанное дело
  const server = await mockSync(page);
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  server.addTask('Разобрать задачу на ДП', {
    due_date: `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`,
  });
  await page.goto('/today');
  const tip = page.locator('.tip');
  await expect(tip).toBeVisible();
  // нажимаем и сразу смотрим: подсказка ещё на месте и тает, а не пропадает в тот же кадр
  const fading = await page.evaluate(() => {
    [...document.querySelectorAll('button')].find((b) => b.textContent === 'Позже')!.click();
    const t = document.querySelector('.tip');
    return !!t;
  });
  expect(fading).toBe(true);
  await expect(tip).toHaveCount(0);
  await expect(page.getByRole('heading', { name: 'Дела' })).toBeAttached();
});

test('капля: подсветку можно перетащить, а быстрый свайп открывает соседний раздел', async ({
  page,
}) => {
  test.skip((page.viewportSize()?.width ?? 1280) >= 900, 'капля — только на телефоне');
  await page.goto('/today');
  const dock = page.getByRole('navigation', { name: 'Разделы' });
  const today = (await dock.getByRole('button', { name: 'Сегодня' }).boundingBox())!;
  const planner = (await dock.getByRole('button', { name: 'Planner' }).boundingBox())!;
  const y = today.y + today.height / 2;
  // медленно тащим подсветку с «Сегодня» на Planner
  await page.mouse.move(today.x + today.width / 2, y);
  await page.mouse.down();
  for (let i = 1; i <= 12; i++)
    await page.mouse.move(today.x + today.width / 2 + ((planner.x - today.x) * i) / 12, y);
  await page.waitForTimeout(150);
  await page.mouse.up();
  await expect(page).toHaveURL(/\/planner$/);
  // быстрый короткий свайп влево (меньше половины доли раздела) — всё равно соседний раздел.
  // Скорость считается по точкам за последние 100 мс, включая отпускание; события идут внутри
  // страницы через 16 мс, как кадры настоящего пальца, — задержки связи с браузером в CI
  // не превращают быстрый свайп в «палец остановился».
  const pb = (await dock.getByRole('button', { name: 'Planner' }).boundingBox())!;
  await page.evaluate(
    async ({ x, y }) => {
      const target = document.elementFromPoint(x, y)!;
      const fire = (type: string, cx: number) =>
        target.dispatchEvent(
          new PointerEvent(type, {
            bubbles: true,
            cancelable: true,
            composed: true,
            pointerId: 1,
            pointerType: 'touch',
            isPrimary: true,
            button: 0,
            buttons: type === 'pointerup' ? 0 : 1,
            clientX: cx,
            clientY: y,
          }),
        );
      const frame = () => new Promise((done) => setTimeout(done, 16));
      fire('pointerdown', x);
      for (const dx of [10, 20, 30]) {
        await frame();
        fire('pointermove', x - dx);
      }
      await frame();
      fire('pointerup', x - 30);
    },
    { x: pb.x + pb.width / 2, y },
  );
  // слева от Planner в панели — «Сегодня» (D-945: «Входящие» ушли в «Ещё»)
  await expect(page).toHaveURL(/\/today$/);
});

test('капля: свайп к «Ещё» открывает окно, а подсветка возвращается к разделу', async ({
  page,
}) => {
  test.skip((page.viewportSize()?.width ?? 1280) >= 900, 'капля — только на телефоне');
  await page.goto('/planner');
  const dock = page.getByRole('navigation', { name: 'Разделы' });
  const pb = (await dock.getByRole('button', { name: 'Planner' }).boundingBox())!;
  const y = pb.y + pb.height / 2;
  // быстрый свайп вправо, к «Ещё» (события внутри страницы, как кадры пальца)
  await page.evaluate(
    async ({ x, y }) => {
      const target = document.elementFromPoint(x, y)!;
      const fire = (type: string, cx: number) =>
        target.dispatchEvent(
          new PointerEvent(type, {
            bubbles: true,
            cancelable: true,
            composed: true,
            pointerId: 1,
            pointerType: 'touch',
            isPrimary: true,
            button: 0,
            buttons: type === 'pointerup' ? 0 : 1,
            clientX: cx,
            clientY: y,
          }),
        );
      const frame = () => new Promise((done) => setTimeout(done, 16));
      fire('pointerdown', x);
      for (const dx of [10, 20, 30]) {
        await frame();
        fire('pointermove', x + dx);
      }
      await frame();
      fire('pointerup', x + 30);
    },
    { x: pb.x + pb.width / 2, y },
  );
  const sheet = page.getByRole('dialog', { name: 'Ещё' });
  await expect(sheet).toBeVisible();
  await expect(page).toHaveURL(/\/planner$/);
  await page.keyboard.press('Escape');
  await expect(sheet).toBeHidden();
  // подсветка доехала обратно к Planner, а не осталась у «Ещё»
  await expect
    .poll(async () =>
      dock.evaluate((el) => {
        const ind = [...el.querySelectorAll('i.q-dock-ind')].map((i) => i.getBoundingClientRect());
        const b = el.querySelector('[aria-current="page"]')!.getBoundingClientRect();
        return Math.abs((ind[0]!.left + ind[2]!.right) / 2 - (b.left + b.right) / 2);
      }),
    )
    .toBeLessThan(4);
  await expect(dock.getByRole('button', { name: 'Planner' })).toHaveAttribute(
    'aria-current',
    'page',
  );
});

test.describe('капля на дробном масштабе экрана (ПК, 125 %)', () => {
  test.use({ deviceScaleFactor: 1.25 });

  test('капля: иконка не уезжает при нажатии, у капли зазор и скругление на любой ширине', async ({
    page,
  }) => {
    await page.goto('/settings');
    const dock = page.getByRole('navigation', { name: 'Разделы' });
    for (const width of [360, 545, 733, 899]) {
      await page.setViewportSize({ width, height: 700 });
      await expect(dock).toBeVisible();
      await page.waitForTimeout(400);
      // середины обеих пилюль кончаются в своих скруглённых концах, а не вылезают в зазор
      const g = await dock.evaluate((el) => {
        const r = el.getBoundingClientRect();
        const [n, c] = [0, 3].map((k) => {
          const p = [...el.querySelectorAll('i.q-dock-body')]
            .slice(k, k + 3)
            .map((i) => i.getBoundingClientRect());
          return {
            mid: p[1]!.right - r.left,
            cap: p[2]!.right - r.left,
            cap0: p[0]!.left - r.left,
          };
        });
        return { W: (el as HTMLElement).offsetWidth, n: n!, c: c! };
      });
      // панель 64 px + зазор 8 (DESIGN_SYSTEM §5)
      expect(g.n.cap, `ширина ${width}`).toBeCloseTo(g.W - 72, 0);
      expect(g.n.mid).toBeLessThanOrEqual(g.n.cap - 14);
      expect(g.c.cap0 - g.n.cap).toBeCloseTo(8, 0);
      expect(g.c.mid).toBeLessThanOrEqual(g.c.cap - 14);
    }
    // Настройки живут в «Ещё»: нажатая «Ещё» сжимается на месте — в своей подсветке, а не уезжает
    const btn = dock.getByRole('button', { name: 'Ещё', exact: true });
    const box = (await btn.boundingBox())!;
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.mouse.down();
    await page.waitForTimeout(250);
    const pressed = await dock.evaluate((el) => {
      const b = el.querySelector('[aria-current="page"]')!.getBoundingClientRect();
      const i = [...el.querySelectorAll('i.q-dock-ind')].map((x) => x.getBoundingClientRect());
      return {
        scale: getComputedStyle(el.querySelector('[aria-current="page"]')!).scale,
        b: (b.left + b.right) / 2,
        ind: (i[0]!.left + i[2]!.right) / 2,
      };
    });
    await page.mouse.up();
    expect(pressed.scale).not.toBe('none');
    // раньше иконка уезжала на ~100 px; пара пикселей — подсветка ещё доезжает после смены ширины
    expect(Math.abs(pressed.b - pressed.ind)).toBeLessThan(4);
  });
});

test('микрофон не сворачивает строку Command', async ({ page }) => {
  test.skip((page.viewportSize()?.width ?? 1280) >= 900, 'капля Command — только на телефоне');
  await fakeMicrophone(page);
  await page.goto('/today');
  await page.getByRole('button', { name: 'Открыть Command' }).click();
  const input = page.getByRole('combobox', { name: 'Строка Command' });
  await expect(input).toBeFocused();
  const dock = page.getByRole('navigation', { name: 'Разделы' });
  // идёт запись (CMD-005b): вместо поля таймер, а строка остаётся раскрытой
  await page.getByRole('button', { name: 'Записать голосом' }).click();
  await expect(page.getByRole('button', { name: 'Остановить и отправить' })).toBeVisible();
  await page.waitForTimeout(300);
  await expect(dock).toHaveClass(/q-open/);
  // передумал — снова в поле, строка не свернулась
  await page.getByRole('button', { name: 'Отменить' }).click();
  await expect(input).toBeFocused();
  await expect(dock).toHaveClass(/q-open/);
});

test('своя прокрутка: системной полосы нет, по точке у края — к заголовку', async ({ page }) => {
  await page.goto('/design');
  await expect(page.locator('html')).toHaveClass(/q-own-scroll/);
  const edge = page.getByRole('navigation', { name: 'Заголовки страницы' });
  const label = edge.getByRole('button', { name: 'ХАРАКТЕРЫ' });
  await expect(label).toBeAttached();
  // зажали край — линии разложились ровно, нажали на название — страница едет к заголовку
  const box = (await edge.boundingBox())!;
  await page.mouse.move(box.x + box.width / 2, box.y + 20);
  await expect(edge).toHaveClass(/q-edge-open/);
  await label.click();
  await expect
    .poll(() =>
      page
        .getByRole('heading', { name: 'ХАРАКТЕРЫ' })
        .evaluate((h) => h.parentElement!.getBoundingClientRect().top),
    )
    .toBeLessThan(200);
});
