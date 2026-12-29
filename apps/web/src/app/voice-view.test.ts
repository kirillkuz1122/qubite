import { describe, expect, it } from 'vitest';
import {
  MAX_VOICE_BYTES,
  VOICE_IDLE,
  VOICE_SERVICES,
  acceptedMime,
  apiUrlProblem,
  isBareVoice,
  micError,
  pickVoiceMime,
  recClock,
  takeProblem,
  voiceAudioUrl,
  OWN_KEY_READY,
  voiceOptions,
  voiceReason,
  voiceServiceOf,
  voiceStep,
  type VoiceEvent,
  type VoiceState,
} from './voice-view';

describe('формат записи', () => {
  it('opus в webm, если браузер умеет; иначе mp4 (Safari)', () => {
    expect(pickVoiceMime(() => true)).toBe('audio/webm;codecs=opus');
    expect(pickVoiceMime((t) => t === 'audio/mp4')).toBe('audio/mp4');
    expect(pickVoiceMime((t) => t === 'audio/ogg;codecs=opus')).toBe('audio/ogg;codecs=opus');
    expect(pickVoiceMime(() => false)).toBeNull();
  });

  it('сервер принимает форматы MediaRecorder и не принимает чужие', () => {
    expect(acceptedMime('audio/webm;codecs=opus')).toBe(true);
    expect(acceptedMime('audio/mp4; codecs=mp4a.40.2')).toBe(true);
    expect(acceptedMime('audio/ogg')).toBe(true);
    expect(acceptedMime('video/webm')).toBe(false);
    expect(acceptedMime('')).toBe(false);
  });
});

describe('ошибки микрофона — простыми словами', () => {
  it('запрет, нет микрофона, занят, браузер не умеет', () => {
    expect(micError(new DOMException('x', 'NotAllowedError'))).toMatch(/^Нет доступа к микрофону/);
    expect(micError(new DOMException('x', 'NotFoundError'))).toMatch(/не найден/);
    expect(micError(new DOMException('x', 'NotReadableError'))).toMatch(/занят/);
    expect(micError('unsupported')).toMatch(/не умеет записывать звук/);
    expect(micError('insecure')).toMatch(/https/);
    // В приложении у адреса сайта нет замка: разрешение даёт сам Android.
    window.QubiteAndroid = {} as NonNullable<typeof window.QubiteAndroid>;
    expect(micError(new DOMException('x', 'NotAllowedError'))).toMatch(/настройках Android/);
    delete window.QubiteAndroid;
    expect(micError(new Error('что-то'))).toBe(
      'Не получилось включить микрофон. Попробуйте ещё раз.',
    );
  });
});

describe('состояния кнопки записи', () => {
  const run = (...events: VoiceEvent[]) =>
    events.reduce<VoiceState>((s, e) => voiceStep(s, e), VOICE_IDLE);

  it('готов → разрешение → запись → отправка → готов', () => {
    expect(run({ type: 'start' }).phase).toBe('asking');
    const rec = run({ type: 'start' }, { type: 'live', at: 42 });
    expect(rec).toMatchObject({ phase: 'recording', started: 42 });
    expect(voiceStep(rec, { type: 'heard', text: 'купить хлеб' }).heard).toBe('купить хлеб');
    expect(voiceStep(rec, { type: 'stop' }).phase).toBe('sending');
    expect(
      run({ type: 'start' }, { type: 'live', at: 1 }, { type: 'stop' }, { type: 'sent' }),
    ).toEqual(VOICE_IDLE);
  });

  it('отмена — без записи; ошибка — обратно в «готов» с текстом', () => {
    expect(run({ type: 'start' }, { type: 'cancel' })).toEqual(VOICE_IDLE);
    expect(run({ type: 'start' }, { type: 'live', at: 1 }, { type: 'cancel' })).toEqual(VOICE_IDLE);
    const failed = run({ type: 'start' }, { type: 'fail', error: 'нет доступа' });
    expect(failed).toEqual({ ...VOICE_IDLE, error: 'нет доступа' });
    // новая попытка стирает старую ошибку
    expect(voiceStep(failed, { type: 'start' })).toMatchObject({ phase: 'asking', error: null });
    expect(voiceStep(failed, { type: 'dismiss' }).error).toBeNull();
  });

  it('лишние события ничего не ломают', () => {
    expect(run({ type: 'stop' })).toEqual(VOICE_IDLE);
    expect(run({ type: 'live', at: 5 })).toEqual(VOICE_IDLE);
    const sending = run({ type: 'start' }, { type: 'live', at: 1 }, { type: 'stop' });
    expect(voiceStep(sending, { type: 'cancel' })).toBe(sending);
    expect(voiceStep(sending, { type: 'start' })).toBe(sending);
  });
});

describe('готовая запись', () => {
  it('случайное нажатие, тишина, слишком большая, чужой формат', () => {
    const ok = { ms: 3000, size: 40_000, mime: 'audio/webm;codecs=opus' };
    expect(takeProblem(ok)).toBeNull();
    expect(takeProblem({ ...ok, ms: 200 })).toMatch(/Слишком коротко/);
    expect(takeProblem({ ...ok, size: 0 })).toMatch(/ничего не записал/);
    expect(takeProblem({ ...ok, size: MAX_VOICE_BYTES + 1 })).toMatch(/слишком большой/);
    expect(takeProblem({ ...ok, mime: 'audio/x-unknown' })).toMatch(/формате/);
  });

  it('таймер «сколько из двух минут»', () => {
    expect(recClock(0)).toBe('0:00 / 2:00');
    expect(recClock(7_400)).toBe('0:07 / 2:00');
    expect(recClock(125_000)).toBe('2:00 / 2:00');
  });
});

describe('запись во «Входящих»', () => {
  it('без текста — только «Голосовая запись» от сервера', () => {
    expect(isBareVoice('voice', 'Голосовая запись')).toBe(true);
    expect(isBareVoice('voice', 'Купить хлеб')).toBe(false);
    expect(isBareVoice('text', 'Голосовая запись')).toBe(false);
    expect(voiceAudioUrl('a b')).toBe('/api/v1/inbox/a%20b/audio');
  });

  it('причина без текста — простыми словами', () => {
    expect(voiceReason(null)).toBe('текста нет — послушай запись');
    expect(voiceReason('Нет разрешения на AI-распознавание')).toMatch(/не подключено/);
    expect(voiceReason('Не удалось распознать речь. Аудиозапись сохранена')).toMatch(/не разобрал/);
    expect(voiceReason('Устройство не передало распознанный текст')).toMatch(/браузер/);
    expect(voiceReason('Распознавание со своим ключом пока не поддерживается')).toMatch(
      /свой ключ/,
    );
    expect(voiceReason('Ключ распознавания не задан')).toBe('свой ключ не задан — послушай запись');
    expect(voiceReason('Локальный Whisper не ответил')).toBe(
      'локальный Whisper не ответил — послушай запись',
    );
    expect(voiceReason('Новая причина')).toBe('новая причина');
  });
});

describe('способы распознавания', () => {
  it('все четыре работают; встроенное на телефоне — браузер или Android', () => {
    const all = voiceOptions(true, true, 'elevenlabs');
    expect(all.map((o) => o.value)).toEqual(['cloud', 'device', 'own_key', 'local']);
    expect(all[0]!.label).toBe('Облако (ElevenLabs) — по умолчанию');
    // Названо то, что работает на самом деле, а не то, что было когда-то.
    const free = voiceOptions(true, true, 'ds_free')[0]!;
    expect(free.label).toBe('Облако (GigaChat через ds-free) — по умолчанию');
    expect(free.hint).toMatch(/бесплатно/);
    expect(voiceOptions(true, true, null)[0]!.label).toBe('Облако — по умолчанию');
    expect(all.filter((o) => o.disabled)).toEqual([]);
    expect(all.some((o) => o.note === 'Появится в следующем обновлении')).toBe(false);
    expect(all.find((o) => o.value === 'device')!.hint).toMatch(
      /На телефоне это распознавание браузера или Android/,
    );
    expect(all.find((o) => o.value === 'own_key')!.hint).toMatch(/Платите вы сами/);
    expect(all.find((o) => o.value === 'local')!.hint).toMatch(/Whisper на вашем компьютере/);
  });

  it('браузер не умеет распознавать — встроенное недоступно и сказано почему', () => {
    const device = voiceOptions(false, true).find((o) => o.value === 'device')!;
    expect(device.disabled).toBe(true);
    expect(device.note).toMatch(/не умеет/);
    expect(voiceOptions(false, true).filter((o) => o.disabled)).toHaveLength(1);
  });

  it('сервер «своего ключа» готов — вариант включён', () => {
    expect(OWN_KEY_READY).toBe(true);
    expect(voiceOptions(true).find((o) => o.value === 'own_key')!.disabled).toBeFalsy();
  });

  it('если флаг выключить, «Свой ключ» нельзя выбрать', () => {
    const own = voiceOptions(true, false).find((o) => o.value === 'own_key')!;
    expect(own.disabled).toBe(true);
    expect(own.note).toBe('Появится в следующем обновлении');
    expect(voiceOptions(true, false).filter((o) => o.disabled)).toHaveLength(1);
  });
});

describe('сервис для своего ключа', () => {
  it('узнаёт OpenAI и Groq по адресу и модели, остальное — «Другой»', () => {
    expect(voiceServiceOf(null, null)).toBe('openai');
    expect(voiceServiceOf('https://api.openai.com/v1/', 'whisper-1')).toBe('openai');
    expect(voiceServiceOf('https://api.groq.com/openai/v1', 'whisper-large-v3-turbo')).toBe('groq');
    expect(voiceServiceOf('https://api.groq.com/openai/v1', null)).toBe('groq');
    expect(voiceServiceOf('https://api.openai.com/v1', 'gpt-4o-transcribe')).toBe('other');
    expect(voiceServiceOf('https://stt.example.com/v1', 'whisper-1')).toBe('other');
    expect(VOICE_SERVICES.map((s) => [s.label, s.base_url, s.model])).toEqual([
      ['OpenAI', 'https://api.openai.com/v1', 'whisper-1'],
      ['Groq', 'https://api.groq.com/openai/v1', 'whisper-large-v3-turbo'],
    ]);
  });

  it('свой адрес: пустой или не адрес — подсказка', () => {
    expect(apiUrlProblem('https://stt.example.com/v1')).toBeNull();
    expect(apiUrlProblem(' ')).toMatch(/Впишите/);
    expect(apiUrlProblem('stt.example.com')).toMatch(/Адрес вида/);
  });
});
