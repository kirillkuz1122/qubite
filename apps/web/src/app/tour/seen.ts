/** Кому на этом устройстве уже показали знакомство (D-1235): у каждого аккаунта своё. */
export type TourKind = 'phone' | 'wide';

const KEY = 'qubite.tour.v1';
/** Вместо аккаунта — «всем на этом устройстве». */
const ANYONE = '*';

function read(): Record<string, TourKind[]> {
  try {
    const saved: unknown = JSON.parse(localStorage.getItem(KEY) ?? '{}');
    return saved && typeof saved === 'object' ? (saved as Record<string, TourKind[]>) : {};
  } catch {
    return {};
  }
}

export function tourSeen(account: string, kind: TourKind): boolean {
  const all = read();
  return [account, ANYONE].some((who) => Array.isArray(all[who]) && all[who].includes(kind));
}

/** Для разработки: следующий заход — как первый после регистрации. */
export function forgetTour(account: string) {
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
  const all = read();
  try {
    localStorage.setItem(
      KEY,
      JSON.stringify({ ...all, [account]: [...new Set([...(all[account] ?? []), kind])] }),
    );
  } catch {
    // Хранилище закрыто — покажем и в следующий раз.
  }
}
