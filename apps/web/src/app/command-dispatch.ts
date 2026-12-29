import type { components } from '@qubite/api-client';
import { api } from '../api';
import { Fail, must } from '../auth/client';

export type DispatchRequest = components['schemas']['DispatchRequest'];
export type DispatchResult = components['schemas']['DispatchResult'];
export type CommandKind = components['schemas']['CommandKind'];

export function dispatchCommand(body: DispatchRequest) {
  return must(api.POST('/api/command/dispatch', { body }));
}

export function reclassifyCommand(id: string, kind: CommandKind) {
  return must(
    api.POST('/api/command/dispatch/{id}/reclassify', {
      params: { path: { id } },
      body: { kind },
    }),
  );
}

/** Сколько ждать ответа агента: он думает основательно и делает дело по шагам. */
const AGENT_WAIT_MS = 180_000;
const AGENT_POLL_MS = 1_500;
/** Столько сообщений за раз. */
const AGENT_PAGE = 50;

/**
 * Дождаться ответа агента на поручение. Отвечает он в своём разговоре, а человек спрашивал здесь.
 * `null` — не дождались: ответ будет в разделе «Агент».
 */
export async function agentReply(
  ticket: components['schemas']['AgentTicket'],
  alive: () => boolean,
): Promise<string | null> {
  // Разговор общий: пока ждём, в нём могут появиться и другие сообщения. Читаем дальше, а не одно и то же.
  let after = ticket.seq;
  for (let waited = 0; waited < AGENT_WAIT_MS && alive(); waited += AGENT_POLL_MS) {
    await new Promise((resolve) => setTimeout(resolve, AGENT_POLL_MS));
    try {
      for (let full = true; full && alive();) {
        const { messages } = await must(
          api.GET('/api/v1/agent/chat', { params: { query: { after, limit: AGENT_PAGE } } }),
        );
        const reply = messages.find((message) => message.reply_to === ticket.id);
        if (reply) return reply.text;
        after = messages.at(-1)?.seq ?? after;
        full = messages.length === AGENT_PAGE;
      }
    } catch {
      // Связь мигнула — спросим ещё раз.
    }
  }
  return null;
}

export async function answerFromPult(number: number, answer: string, id: string) {
  const text = answer.trim();
  try {
    await dispatchCommand({ source: 'pult', id, text: `ответить на #${number}: ${text}` });
  } catch (e) {
    // Этот код возможен только до начала записи комментария.
    if (!(e instanceof Fail) || e.code !== 'command_gateway_unavailable') throw e;
    await must(
      api.POST('/api/owner/work/questions/{number}/answer', {
        params: { path: { number } },
        body: { answer: text },
      }),
    );
  }
}
