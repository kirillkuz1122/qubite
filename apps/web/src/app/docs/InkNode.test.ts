import { $getRoot, createEditor } from 'lexical';
import { expect, it } from 'vitest';
import * as Y from 'yjs';
import { slashItems } from './blocks';
import { $isInkNode } from './InkNode';
import { DOC_NODES, $exportMarkdown, $extractLinks, $importMarkdown } from './markdown';
import { plainPreview } from './preview';
import { markdownToYUpdate, renderDocText } from './render';
import { blocksFromDoc } from './versions-diff';

const id = '11111111-1111-4111-8111-111111111111';
const text = `До рисунка\n![Рисунок](qubite-ink://${id})\nПосле`;
const editor = () =>
  createEditor({
    nodes: DOC_NODES,
    onError: (error) => {
      throw error;
    },
  });

it('рисунок — отдельный блок и переживает Markdown туда и обратно', () => {
  const e = editor();
  e.update(() => $importMarkdown(text), { discrete: true });
  e.getEditorState().read(() => {
    const node = $getRoot().getChildAtIndex(1);
    expect($isInkNode(node) && node.getTarget()).toBe(id);
    expect($exportMarkdown()).toBe(text);
    // Рисунок — не упоминание: в связи объектов он не попадает.
    expect($extractLinks()).toEqual([]);
  });
  const copy = editor();
  copy.setEditorState(copy.parseEditorState(JSON.stringify(e.getEditorState().toJSON())));
  expect(copy.getEditorState().read(() => $exportMarkdown())).toBe(text);
});

it('рисунок доезжает через Yjs, виден в версиях и в превью', () => {
  const doc = new Y.Doc();
  Y.applyUpdate(doc, markdownToYUpdate(text));
  expect(renderDocText(doc)).toBe(text);
  expect(blocksFromDoc(doc).map((block) => block.text)).toEqual(text.split('\n'));
  expect(plainPreview(text)).toBe('До рисунка Рисунок После');
});

it('обычная картинка Markdown остаётся текстом', () => {
  const e = editor();
  const plain = '![Кот](https://example.org/cat.png)';
  e.update(() => $importMarkdown(plain), { discrete: true });
  expect(e.getEditorState().read(() => $getRoot().getChildren().some($isInkNode))).toBe(false);
});

it('«Рисунок» есть в `/`-меню', () => {
  expect(slashItems('рис').map((item) => item.kind)).toEqual(['ink']);
  expect(slashItems('').at(-1)?.kind).toBe('ink');
  expect(slashItems('код').map((item) => item.kind)).toEqual(['code']);
});
