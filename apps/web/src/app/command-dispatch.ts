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

/**
 * Дождаться ответа агента на поручение. Отвечает он в своём разговоре, а человек спрашивал здесь.
 * `null` — не дождались: ответ будет в разделе «Агент».
 */
export async function agentReply(
  ticket: components['schemas']['AgentTicket'],
  alive: () => boolean,
): Promise<string | null> {
  for (let waited = 0; waited < AGENT_WAIT_MS && alive(); waited += AGENT_POLL_MS) {
    await new Promise((resolve) => setTimeout(resolve, AGENT_POLL_MS));
    try {
      const chat = await must(
        api.GET('/api/v1/agent/chat', { params: { query: { after: ticket.seq, limit: 50 } } }),
      );
      const reply = chat.messages.find((message) => message.reply_to === ticket.id);
      if (reply) return reply.text;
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
