/** Кому на этом устройстве уже показали знакомство (D-1235): у каждого аккаунта своё. */
export type TourKind = 'phone' | 'wide';

const KEY = 'qubite.tour.v1';
/** Вместо аккаунта — «всем на этом устройстве». */
const ANYONE = '*';
/** Запас в памяти: если localStorage закрыт или полон, закрытое знакомство не откроется снова. */
const seenHere = new Set<string>();
const stamp = (account: string, kind: TourKind) => `${account}:${kind}`;

function read(): Record<string, TourKind[]> {
  try {
    const saved: unknown = JSON.parse(localStorage.getItem(KEY) ?? '{}');
    return saved && typeof saved === 'object' ? (saved as Record<string, TourKind[]>) : {};
  } catch {
    return {};
  }
}

export function tourSeen(account: string, kind: TourKind): boolean {
  if (seenHere.has(stamp(account, kind)) || seenHere.has(stamp(ANYONE, kind))) return true;
  const all = read();
  return [account, ANYONE].some((who) => Array.isArray(all[who]) && all[who].includes(kind));
}

/** Для разработки: следующий заход — как первый после регистрации. */
export function forgetTour(account: string) {
  for (const who of [account, ANYONE]) {
    seenHere.delete(stamp(who, 'phone'));
    seenHere.delete(stamp(who, 'wide'));
  }
  const all = read();
  delete all[account];
  delete all[ANYONE];
  try {
    localStorage.setItem(KEY, JSON.stringify(all));
  } catch {
    // Хранилище закрыто — и забывать нечего.
  }
}

export function markTourSeen(account: string, kind: TourKind) {
  seenHere.add(stamp(account, kind));
  const all = read();
  try {
    localStorage.setItem(
      KEY,
      JSON.stringify({ ...all, [account]: [...new Set([...(all[account] ?? []), kind])] }),
    );
  } catch {
    // Хранилище закрыто — в этой сессии запомнили в памяти.
  }
}
