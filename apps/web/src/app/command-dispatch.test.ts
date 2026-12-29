import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { agentReply, answerFromPult } from './command-dispatch';

const { get, post } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('../api', () => ({ api: { GET: get, POST: post } }));

beforeEach(() => {
  get.mockReset();
  post.mockReset();
});

const oldPath = '/api/owner/work/questions/{number}/answer';

function refusal(status: number, error: string) {
  return { response: { ok: false, status }, error: { error, message: 'Отказ' } };
}

describe('Ответ из Пульта через Command', () => {
  it('передаёт номер и текст диспетчеру', async () => {
    post.mockResolvedValue({ response: { ok: true } });
    await answerFromPult(7, ' По первому варианту ', 'request-7');
    expect(post).toHaveBeenCalledExactlyOnceWith('/api/command/dispatch', {
      body: { id: 'request-7', source: 'pult', text: 'ответить на #7: По первому варианту' },
    });
  });

  it('использует прежний путь при недоступности шлюза', async () => {
    post
      .mockResolvedValueOnce(refusal(503, 'command_gateway_unavailable'))
      .mockResolvedValueOnce({ response: { ok: true } });
    await answerFromPult(7, 'Да', 'request-7');
    expect(post).toHaveBeenNthCalledWith(2, oldPath, {
      params: { path: { number: 7 } },
      body: { answer: 'Да' },
    });
  });

  it('после ошибки GitHub не повторяет запись комментария другим путём', async () => {
    post.mockResolvedValueOnce(refusal(502, 'github_unavailable'));
    await expect(answerFromPult(7, 'Да', 'request-7')).rejects.toMatchObject({ status: 502 });
    expect(post).toHaveBeenCalledTimes(1);
  });
});

describe('Ответ агента на поручение', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());
  const chat = (...messages: object[]) => ({ response: { ok: true }, data: { messages } });

  it('спрашивает, пока агент не ответит именно на это сообщение; обрыв связи не мешает', async () => {
    get
      .mockResolvedValueOnce(chat({ id: 'x', reply_to: 'чужое', text: 'не то' }))
      .mockRejectedValueOnce(new TypeError('нет сети'))
      .mockResolvedValueOnce(chat({ id: 'y', reply_to: 'моё', text: 'Готово' }));
    const reply = agentReply({ id: 'моё', seq: 7 }, () => true);
    await vi.advanceTimersByTimeAsync(5_000);
    await expect(reply).resolves.toBe('Готово');
    expect(get).toHaveBeenCalledWith('/api/v1/agent/chat', {
      params: { query: { after: 7, limit: 50 } },
    });
  });

  it('между поручением и ответом много чужих сообщений — дочитывает до своего', async () => {
    const other = (from: number, count: number) =>
      Array.from({ length: count }, (_, i) => ({
        id: `${from + i}`,
        seq: from + i,
        reply_to: null,
      }));
    get
      .mockResolvedValueOnce(chat(...other(8, 50)))
      .mockResolvedValueOnce(chat(...other(58, 3)))
      .mockResolvedValueOnce(chat({ id: 'y', seq: 61, reply_to: 'моё', text: 'Готово' }));
    const reply = agentReply({ id: 'моё', seq: 7 }, () => true);
    await vi.advanceTimersByTimeAsync(5_000);
    await expect(reply).resolves.toBe('Готово');
    const asked = get.mock.calls.map((call) => call[1].params.query.after);
    expect(asked.slice(-3)).toEqual([7, 57, 60]);
  });

  it('не дождался или сменился аккаунт — отвечает null и больше не спрашивает', async () => {
    get.mockResolvedValue(chat());
    const late = agentReply({ id: 'моё', seq: 7 }, () => true);
    await vi.advanceTimersByTimeAsync(181_000);
    await expect(late).resolves.toBeNull();
    const calls = get.mock.calls.length;
    await expect(agentReply({ id: 'моё', seq: 7 }, () => false)).resolves.toBeNull();
    expect(get).toHaveBeenCalledTimes(calls);
  });
});
