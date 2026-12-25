import {
  $applyNodeReplacement,
  DecoratorNode,
  type LexicalNode,
  type NodeKey,
  type SerializedLexicalNode,
} from 'lexical';
import { coverPicture } from '../ink';

export type SerializedInkNode = SerializedLexicalNode & { target: string };

/**
 * Рисунок из «Рисования» отдельным блоком документа. В Yjs — только ID: картинка всегда свежая,
 * её отдаёт сервер, а правится рисунок на планшете.
 */
export class InkNode extends DecoratorNode<null> {
  __target: string;

  static override getType(): string {
    return 'qubite-ink';
  }

  static override clone(node: InkNode): InkNode {
    return new InkNode(node.__target, node.__key);
  }

  constructor(target = '', key?: NodeKey) {
    super(key);
    this.__target = target;
  }

  getTarget(): string {
    return this.getLatest().__target;
  }

  override isInline(): boolean {
    return false;
  }

  override getTextContent(): string {
    return 'Рисунок';
  }

  override createDOM(): HTMLElement {
    const dom = document.createElement('div');
    dom.className = 'docs-ink';
    dom.contentEditable = 'false';
    const target = this.getTarget();
    const link = document.createElement('a');
    link.href = `/ink/${encodeURIComponent(target)}`;
    link.dataset.ink = target;
    link.setAttribute('aria-label', 'Открыть рисунок');
    const picture = document.createElement('img');
    picture.alt = 'Рисунок';
    picture.addEventListener('error', () => (dom.dataset.empty = ''));
    picture.addEventListener('load', () => delete dom.dataset.empty);
    picture.src = coverPicture(target, Date.now());
    const empty = document.createElement('span');
    empty.textContent = 'Рисунок ещё не приехал с планшета';
    link.append(picture, empty);
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.className = 'docs-ink-remove';
    remove.textContent = 'Убрать';
    remove.setAttribute('aria-label', 'Убрать рисунок из документа');
    dom.append(link, remove);
    return dom;
  }

  override updateDOM(): boolean {
    return false;
  }

  override decorate(): null {
    return null;
  }

  override exportJSON(): SerializedInkNode {
    return { ...super.exportJSON(), target: this.getTarget() };
  }

  static override importJSON(value: SerializedInkNode): InkNode {
    return $createInkNode(value.target);
  }
}

export function $createInkNode(target: string): InkNode {
  return $applyNodeReplacement(new InkNode(target));
}

export function $isInkNode(node: LexicalNode | null | undefined): node is InkNode {
  return node instanceof InkNode;
}
