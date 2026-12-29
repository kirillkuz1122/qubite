/**
 * Знакомство с Qubite (D-1235). Телефон: Элик показывает жест пальцем-подсказкой, человек повторяет
 * его на настоящем экране — получилось, следующий. ПК: рамка идёт по разделам и рассказывает, где что.
 * Ничего не закрывает собой экран: всё, о чём рассказ, работает тут же.
 */
import { Button, Companion, DotText, Gang, type CompanionHandle, type NavItem } from '@qubite/ui';
import { useRouter } from '@tanstack/react-router';
import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import type { TourKind } from './seen';
import { ABOUT, PHONE, WIDE_STEPS, type Point, type TourLog, type TourNow } from './steps';
import './tour.css';

/** Сколько радуемся, прежде чем показать следующий жест. */
const YES_MS = 1_100;
/** Палец-подсказка возвращается, когда человек столько не трогает экран. */
const QUIET_MS = 1_800;
/** Раздел за разделом на ПК. */
const NEXT_MS = 3_200;

export function Tour({
  kind,
  now,
  sections,
  onEnd,
}: {
  kind: TourKind;
  now: TourNow;
  sections: NavItem[];
  onEnd: () => void;
}) {
  const [stage, setStage] = useState<'hello' | 'show' | 'bye'>('hello');
  if (stage === 'show') {
    const next = () => setStage('bye');
    return kind === 'phone' ? (
      <PhoneTour now={now} onDone={next} onEnd={onEnd} />
    ) : (
      <WideTour sections={sections} onDone={next} onEnd={onEnd} />
    );
  }
  const hello = stage === 'hello';
  return (
    <div className="tour-hall">
      <section
        className="tour-card tour-hello"
        role="dialog"
        aria-label={hello ? 'Знакомство' : 'Готово'}
      >
        <Gang pitch={3.2} label="Элик, Прото, Нейт и Фоти" />
        <DotText text={hello ? 'ПРИВЕТ!' : 'ВОТ И ВСЁ!'} pitch={4} repel={0} />
        <p>
          {hello
            ? kind === 'phone'
              ? 'Qubite слушается пальца. Полминуты — и всё будет открываться одним движением.'
              : 'Это Qubite: дела, мысли, заметки и помощники в одном месте. Показать, где что лежит?'
            : kind === 'phone'
              ? 'Док собери под себя: «Ещё» → «Изменить». Повторить жесты можно в Настройках.'
              : 'Начни с Command: запиши первое дело. Повторить рассказ можно в Настройках.'}
        </p>
        <div className="tour-act">
          {hello && (
            <Button variant="quiet" onClick={onEnd}>
              Сам разберусь
            </Button>
          )}
          <Button variant="fill" onClick={() => (hello ? setStage('show') : onEnd())}>
            {hello ? 'Показать' : 'Поехали'}
          </Button>
        </div>
      </section>
    </div>
  );
}

/** Карточка рассказа: Элик, название из точек, фраза, где мы и что дальше. */
function Card({
  title,
  text,
  step,
  steps,
  next,
  happy = false,
  className,
  style,
  onNext,
  onEnd,
}: {
  title: string;
  text: ReactNode;
  step: number;
  steps: number;
  next: string;
  /** Получилось: Элик прыгает, точка шага зеленеет. */
  happy?: boolean;
  className: string;
  style?: React.CSSProperties;
  onNext: () => void;
  onEnd: () => void;
}) {
  const elik = useRef<CompanionHandle>(null);
  useEffect(() => {
    if (happy) elik.current?.jump();
  }, [happy]);
  return (
    <section
      className={`tour-card ${className}`}
      style={style}
      role="dialog"
      aria-label={`Знакомство: ${title}`}
    >
      <div className="tour-top">
        <Companion ref={elik} kind="elik" pitch={3.2} />
        <DotText text={title.toUpperCase()} pitch={3.4} repel={0} label={title} />
      </div>
      <p aria-live="polite">{text}</p>
      <div className="tour-act">
        <span className="tour-steps" role="img" aria-label={`Шаг ${step + 1} из ${steps}`}>
          {Array.from({ length: steps }, (_, i) => (
            <i
              key={i}
              data-now={i === step || undefined}
              data-done={i < step || (i === step && happy) || undefined}
            />
          ))}
        </span>
        <Button size="sm" variant="quiet" onClick={onEnd}>
          Хватит
        </Button>
        <Button size="sm" onClick={onNext}>
          {next}
        </Button>
      </div>
    </section>
  );
}

function PhoneTour({
  now,
  onDone,
  onEnd,
}: {
  now: TourNow;
  onDone: () => void;
  onEnd: () => void;
}) {
  const [step, setStep] = useState(0);
  const [happy, setHappy] = useState(false);
  const router = useRouter();
  const fresh = (): TourLog => ({
    start: now,
    pad: false,
    shade: false,
    command: false,
    back: false,
  });
  const log = useRef<TourLog | null>(null);
  const current = PHONE[step]!;

  const go = () => {
    setHappy(false);
    log.current = null;
    if (step + 1 < PHONE.length) setStep(step + 1);
    else onDone();
  };
  const latest = useRef({ go, now });
  useEffect(() => {
    latest.current = { go, now };
  });

  /* Человек сам делает жест на настоящем экране — мы только замечаем, что вышло. */
  useEffect(() => {
    const seen = (log.current ??= fresh());
    seen.pad ||= now.pad;
    seen.shade ||= now.shade;
    seen.command ||= now.command;
    if (!happy && current.done(now, seen)) setHappy(true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [now.section, now.pad, now.shade, now.command, step]);
  useEffect(
    () =>
      router.history.subscribe(({ action }) => {
        if (action.type !== 'BACK' || !log.current) return;
        log.current.back = true;
        if (current.done(latest.current.now, log.current)) setHappy(true);
      }),
    [router, current],
  );
  useEffect(() => {
    if (!happy) return;
    const timer = setTimeout(() => latest.current.go(), YES_MS);
    return () => clearTimeout(timer);
  }, [happy]);

  return (
    <>
      <Card
        className="tour-phone"
        title={happy ? 'Есть!' : current.title}
        text={current.text}
        step={step}
        steps={PHONE.length}
        happy={happy}
        next="Дальше"
        onNext={go}
        onEnd={onEnd}
      />
      {!happy && !now.pad && !now.shade && !now.command && (
        <Finger key={step} path={current.path} />
      )}
    </>
  );
}

/** Палец-подсказка с хвостом из точек: снова и снова показывает жест, пока человек не начал сам. */
function Finger({ path }: { path: () => Point[] }) {
  const box = useRef<HTMLDivElement>(null);
  const [touched, setTouched] = useState(false);
  useEffect(() => {
    let timer = 0;
    const down = () => {
      clearTimeout(timer);
      setTouched(true);
    };
    const up = () => {
      clearTimeout(timer);
      timer = window.setTimeout(() => setTouched(false), QUIET_MS);
    };
    addEventListener('pointerdown', down);
    addEventListener('pointerup', up);
    addEventListener('pointercancel', up);
    return () => {
      clearTimeout(timer);
      removeEventListener('pointerdown', down);
      removeEventListener('pointerup', up);
      removeEventListener('pointercancel', up);
    };
  }, []);
  useLayoutEffect(() => {
    if (touched) return;
    const points = path();
    const at = ({ x, y }: Point) => `${x.toFixed(1)}px ${y.toFixed(1)}px`;
    const first = points[0]!;
    const last = points.at(-1)!;
    const way = points.slice(1);
    const frames: Keyframe[] = [
      { translate: at(first), scale: 1.5, opacity: 0, offset: 0 },
      { translate: at(first), scale: 1, opacity: 1, offset: 0.14 },
      { translate: at(first), scale: 0.86, opacity: 1, offset: 0.22 },
      ...way.map((point, i) => ({
        translate: at(point),
        scale: 0.86,
        opacity: 1,
        offset: 0.22 + (0.46 * (i + 1)) / way.length,
      })),
      { translate: at(last), scale: 0.86, opacity: 1, offset: 0.74 },
      { translate: at(last), scale: 1.5, opacity: 0, offset: 0.86 },
      { translate: at(last), scale: 1.5, opacity: 0, offset: 1 },
    ];
    const tail = [...(box.current?.children ?? [])].map((dot, i) =>
      dot.animate?.(frames, {
        duration: 2_400,
        delay: i * 40,
        iterations: Infinity,
        easing: 'ease-in-out',
        fill: 'both',
      }),
    );
    return () => tail.forEach((one) => one?.cancel());
  }, [path, touched]);
  return (
    <div ref={box} className="tour-finger" aria-hidden="true" hidden={touched}>
      <b />
      <i />
      <i />
      <i />
      <i />
    </div>
  );
}

function WideTour({
  sections,
  onDone,
  onEnd,
}: {
  sections: NavItem[];
  onDone: () => void;
  onEnd: () => void;
}) {
  const [step, setStep] = useState(0);
  const [at, setAt] = useState(0);
  const [box, setBox] = useState<DOMRect | null>(null);
  const steps = WIDE_STEPS.length + 1;
  const section = step === 0 ? sections[at] : undefined;
  const other = WIDE_STEPS[step - 1];
  const target = section ? `.side [data-nav-target="${section.id}"]` : other?.at;

  /* Рамка сама идёт по разделам; навёл мышь — рассказ о том, что под ней. */
  useEffect(() => {
    if (step !== 0 || at + 1 >= sections.length) return;
    const timer = setTimeout(() => setAt(at + 1), NEXT_MS);
    return () => clearTimeout(timer);
  }, [step, at, sections.length]);
  useEffect(() => {
    if (step !== 0) return;
    const over = (event: PointerEvent) => {
      const row =
        event.target instanceof Element && event.target.closest('.side [data-nav-target]');
      const index = row
        ? sections.findIndex((one) => one.id === (row as HTMLElement).dataset.navTarget)
        : -1;
      if (index >= 0) setAt(index);
    };
    addEventListener('pointerover', over);
    return () => removeEventListener('pointerover', over);
  }, [step, sections]);

  useLayoutEffect(() => {
    const look = () => {
      const found = target ? document.querySelector(target) : null;
      setBox(found?.getClientRects().length ? found.getBoundingClientRect() : null);
    };
    look();
    addEventListener('resize', look);
    return () => removeEventListener('resize', look);
  }, [target]);

  const go = () => {
    if (step + 1 < steps) setStep(step + 1);
    else onDone();
  };
  return (
    <>
      {box && (
        <i
          key={`${Math.round(box.width)}x${Math.round(box.height)}`}
          className="tour-ring"
          style={{
            width: box.width + 8,
            height: box.height + 8,
            translate: `${box.left - 4}px ${box.top - 4}px`,
          }}
          aria-hidden="true"
        />
      )}
      <Card
        className="tour-wide"
        style={beside(box)}
        title={section?.label ?? other?.title ?? ''}
        text={section ? (ABOUT[section.id] ?? '') : other?.text}
        step={step}
        steps={steps}
        next="Дальше"
        onNext={go}
        onEnd={onEnd}
      />
    </>
  );
}

const CARD = { width: 340, height: 200, gap: 20 };

/** Место карточки у того, о чём рассказ: справа, а не помещается — слева или над ним. */
function beside(box: DOMRect | null): React.CSSProperties {
  if (!box) return { translate: `${(innerWidth - CARD.width) / 2}px ${innerHeight * 0.3}px` };
  const right = box.right + CARD.gap;
  const fits = right + CARD.width < innerWidth;
  const left = box.left - CARD.gap - CARD.width;
  const x = fits ? right : left > 0 ? left : box.left + (box.width - CARD.width) / 2;
  const y = fits || left > 0 ? box.top + box.height / 2 - 60 : box.top - CARD.gap - CARD.height;
  return {
    translate: `${Math.max(16, x).toFixed(0)}px ${Math.max(16, Math.min(innerHeight - CARD.height - 16, y)).toFixed(0)}px`,
  };
}
