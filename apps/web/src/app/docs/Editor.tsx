import { LexicalCollaboration } from '@lexical/react/LexicalCollaborationContext';
import { CollaborationPlugin } from '@lexical/react/LexicalCollaborationPlugin';
import { LexicalComposer } from '@lexical/react/LexicalComposer';
import { useLexicalComposerContext } from '@lexical/react/LexicalComposerContext';
import { ContentEditable } from '@lexical/react/LexicalContentEditable';
import { LexicalErrorBoundary } from '@lexical/react/LexicalErrorBoundary';
import { MarkdownShortcutPlugin } from '@lexical/react/LexicalMarkdownShortcutPlugin';
import { RichTextPlugin } from '@lexical/react/LexicalRichTextPlugin';
import type { DocHandle } from '@qubite/sync-client';
import { Button, Check, Presence, useMedia, useSlide, WIDE } from '@qubite/ui';
import {
  $getNodeByKey,
  $getRoot,
  $getSelection,
  $isRangeSelection,
  BLUR_COMMAND,
  COMMAND_PRIORITY_HIGH,
  COMMAND_PRIORITY_LOW,
  FOCUS_COMMAND,
  FORMAT_TEXT_COMMAND,
  KEY_ENTER_COMMAND,
  KEY_TAB_COMMAND,
  type LexicalEditor,
  type TextFormatType,
} from 'lexical';
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type MouseEvent as ReactMouseEvent,
} from 'react';
import { createPortal } from 'react-dom';
import { LostEdits } from './LostEdits';
import { Drawings, InkPicker } from './Drawings';
import { $createInkNode } from './InkNode';
import { Mentions } from './Mentions';
import type { LinkSource } from './links';
import type { Doc } from 'yjs';
import { caretPoint } from '../../lab/caret';
import { $createBlockNode, $isBlockNode, $orderedNumber, type BlockKind } from './BlockNode';
import { BLOCKS, slashItems, slashQuery, type SlashKind } from './blocks';
import { DOC_NODES, DOC_SHORTCUTS, $exportMarkdown, $importMarkdown } from './markdown';
import { attachMarkdownExport, DocsProvider } from './provider';

interface Slash {
  query: string;
  x: number;
  y: number;
}
interface Todo {
  key: string;
  checked: boolean;
  label: string;
  target: HTMLElement;
}

/** Нижняя граница для `/`-меню: панель блоков, иначе капля (телефон) или строка Command (ПК). */
function menuFloor(tools: Element | null | undefined): number {
  const viewport = window.visualViewport;
  const visible = viewport ? viewport.offsetTop + viewport.height : window.innerHeight;
  if (tools) return Math.min(visible, tools.getBoundingClientRect().top) - 8;
  // капля телефона: 12 + 60 px; строка Command на ПК: 22 + 60 px; плюс 14 px воздуха
  return visible - (window.matchMedia(WIDE).matches ? 96 : 86);
}

/** Где открыть `/`-меню: под строкой, а если внизу не помещается — над ней. */
function slashPoint(root: HTMLElement | null, height: number, floor: number) {
  const below = caretPoint(root);
  const selection = window.getSelection();
  if (!root || !selection?.rangeCount) return below;
  let line = selection.getRangeAt(0).getBoundingClientRect();
  if (line.height === 0) {
    const node = selection.anchorNode;
    const element = node instanceof Element ? node : node?.parentElement;
    if (element) line = element.getBoundingClientRect();
  }
  const box = root.getBoundingClientRect();
  const roomBelow = floor - line.bottom - 6;
  if (roomBelow >= height || line.top - 6 < roomBelow) return below;
  return { x: below.x, y: line.top - box.top - 6 - height };
}

function $selectedBlocks() {
  const selection = $getSelection();
  if (!$isRangeSelection(selection)) return [];
  const nodes = [...selection.getNodes(), selection.anchor.getNode()];
  return [...new Set(nodes.map((node) => node.getTopLevelElement()).filter($isBlockNode))];
}

function apply(editor: LexicalEditor, kind: BlockKind, slash: boolean) {
  editor.update(() => {
    const selection = $getSelection();
    if (!$isRangeSelection(selection)) return;
    if (slash) {
      const block = selection.anchor.getNode().getTopLevelElement();
      if (!$isBlockNode(block) || slashQuery(block.getTextContent()) === null) return;
      // Удаляем только команду. Вид и текст остаются на том же узле.
      block.clear().select();
    }
    $selectedBlocks().forEach((block) => block.setKind(kind));
  });
  editor.focus();
}

/** Ключ блока под кареткой; из `/`-меню — заодно стереть команду. */
function currentBlock(editor: LexicalEditor, slash: boolean): string | null {
  let key: string | null = null;
  editor.update(
    () => {
      const selection = $getSelection();
      const block = $isRangeSelection(selection)
        ? selection.anchor.getNode().getTopLevelElement()
        : null;
      const target = $isBlockNode(block) ? block : $getRoot().getLastChild();
      if (slash && $isBlockNode(target) && slashQuery(target.getTextContent()) !== null)
        target.clear().select();
      key = target?.getKey() ?? null;
    },
    { discrete: true },
  );
  return key;
}

function insertDrawing(editor: LexicalEditor, after: string | null, id: string) {
  editor.update(() => {
    const block = after ? $getNodeByKey(after) : null;
    const node = $createInkNode(id);
    // Пустая строка остаётся под рисунком: сразу можно писать дальше.
    if ($isBlockNode(block) && block.getTextContent() === '') block.insertBefore(node);
    else if (block) block.insertAfter(node);
    else $getRoot().append(node);
    if (!node.getNextSibling()) node.insertAfter($createBlockNode());
  });
}

export function DocEditor({ handle, linkSource }: { handle: DocHandle; linkSource?: LinkSource }) {
  const provider = useMemo(() => new DocsProvider(handle.doc), [handle]);
  // Чужих курсоров нет (присутствие локальное), а свой Lexical иначе рисует как чужой —
  // со случайным именем («Tiger») и цветом не из темы. Курсоры уходят в скрытый контейнер.
  const cursors = useRef<HTMLDivElement>(null);
  const providerFactory = useCallback(
    (id: string, map: Map<string, Doc>) => {
      map.set(id, provider.doc);
      return provider.asProvider();
    },
    [handle, provider],
  );

  return (
    <LexicalComposer
      initialConfig={{
        namespace: 'qubite-docs',
        nodes: DOC_NODES,
        editorState: null,
        theme: {
          text: {
            bold: 'docs-bold',
            italic: 'docs-italic',
            strikethrough: 'docs-strike',
            code: 'docs-inline-code',
          },
        },
        onError: (error: Error) => {
          throw error;
        },
      }}
    >
      <LexicalCollaboration>
        <LostEdits handle={handle} />
        <RichTextPlugin
          contentEditable={<ContentEditable className="docs-text" aria-label="Текст документа" />}
          ErrorBoundary={LexicalErrorBoundary}
        />
        <MarkdownShortcutPlugin transformers={DOC_SHORTCUTS} />
        <div ref={cursors} hidden />
        <CollaborationPlugin
          id="document"
          providerFactory={providerFactory}
          cursorsContainerRef={cursors}
          shouldBootstrap={true}
          initialEditorState={() => $importMarkdown('')}
          syncCursorPositionsFn={() => {}}
        />
        <Controls handle={handle} provider={provider} />
        <Drawings />
        <Mentions handle={handle} {...(linkSource ? { source: linkSource } : {})} />
      </LexicalCollaboration>
    </LexicalComposer>
  );
}

function Controls({ handle, provider }: { handle: DocHandle; provider: DocsProvider }) {
  const [editor] = useLexicalComposerContext();
  const [slash, setSlash] = useState<Slash | null>(null);
  const [active, setActive] = useState(0);
  const [selection, setSelection] = useState(false);
  const [todos, setTodos] = useState<Todo[]>([]);
  const wide = useMedia(WIDE);
  // Клавиатуру проверить нельзя, поэтому панель блоков на телефоне — только пока пишут (Q-86).
  const [focused, setFocused] = useState(false);
  const bar = useRef<HTMLDivElement>(null);
  const menu = useRef<HTMLDivElement>(null);
  const [formatY, setFormatY] = useState(0);
  const highlight = useSlide(44);
  const items = slash ? slashItems(slash.query) : [];
  // Рисунок: окно выбора монтируется при первом открытии, блок — тот, где стояла каретка.
  const [drawing, setDrawing] = useState<{ after: string | null; open: boolean } | null>(null);
  const draw = useCallback(
    (fromSlash: boolean) => setDrawing({ after: currentBlock(editor, fromSlash), open: true }),
    [editor],
  );
  const pick = useCallback(
    (kind: SlashKind) => {
      if (kind === 'ink') draw(true);
      else apply(editor, kind, true);
      setSlash(null);
    },
    [draw, editor],
  );

  useEffect(() => {
    let alive = true;
    let imported = false;
    // Два вызова в StrictMode не должны повторить импорт.
    const seedKey = 'qubite.seed-imported';
    const importSeed = () => {
      if (!alive || !provider.ready || imported || handle.seedMarkdown === null) return;
      imported = true;
      const seed = handle.seedMarkdown;
      if (!handle.doc.getMap('qubite-local').get(seedKey)) {
        editor.update(() => $importMarkdown(seed, true, handle.links), { discrete: true });
        handle.doc.getMap('qubite-local').set(seedKey, true);
      }
      void handle.markSeeded().catch(() => {
        imported = false;
      });
    };
    const exportText = () => editor.getEditorState().read(() => $exportMarkdown(handle.links));
    const detach = attachMarkdownExport(handle, exportText);
    const stopReady = provider.subscribeReady(importSeed);
    const stop = handle.onStatus(() => {
      queueMicrotask(importSeed);
    });
    importSeed();
    return () => {
      alive = false;
      stop();
      stopReady();
      detach();
    };
  }, [editor, handle, provider]);

  useEffect(
    () =>
      editor.registerUpdateListener(({ editorState }) => {
        editorState.read(() => {
          const selected = $getSelection();
          const block = $isRangeSelection(selected)
            ? selected.anchor.getNode().getTopLevelElement()
            : null;
          const query =
            $isRangeSelection(selected) &&
            selected.isCollapsed() &&
            $isBlockNode(block) &&
            block.getKind() === 'p'
              ? slashQuery(block.getTextContent())
              : null;
          // Высота меню: строки по 44 px, поля 8 px и рамка; не выше 320 px (как в CSS).
          const height = Math.min(320, slashItems(query ?? '').length * 44 + 18);
          setSlash(
            query === null
              ? null
              : {
                  query,
                  ...slashPoint(
                    editor.getRootElement(),
                    height,
                    menuFloor(bar.current?.firstElementChild),
                  ),
                },
          );
          setSelection($isRangeSelection(selected) && !selected.isCollapsed());
          if ($isRangeSelection(selected) && !selected.isCollapsed()) {
            setFormatY(caretPoint(editor.getRootElement()).y);
          }
          // Нумерация зависит также от соседей: обновляем только DOM, не Yjs.
          const checkboxes: Todo[] = [];
          $getRoot()
            .getChildren()
            .filter($isBlockNode)
            .forEach((node) => {
              const dom = editor.getElementByKey(node.getKey());
              if (dom) dom.dataset.number = String($orderedNumber(node));
              const target = dom?.querySelector<HTMLElement>('.docs-block-accessory');
              if (target && node.getKind() === 'todo')
                checkboxes.push({
                  key: node.getKey(),
                  checked: node.getChecked(),
                  label: node.getTextContent(),
                  target,
                });
            });
          setTodos(checkboxes);
        });
      }),
    [editor],
  );

  useEffect(() => {
    const stopFocus = editor.registerCommand(
      FOCUS_COMMAND,
      () => {
        setFocused(true);
        return false;
      },
      COMMAND_PRIORITY_LOW,
    );
    const stopBlur = editor.registerCommand(
      BLUR_COMMAND,
      () => {
        setFocused(false);
        return false;
      },
      COMMAND_PRIORITY_LOW,
    );
    return () => {
      stopFocus();
      stopBlur();
    };
  }, [editor]);

  useEffect(() => {
    // Esc, затем Tab/Shift+Tab — выход из текста к соседним элементам (как в редакторах кода):
    // иначе Tab только меняет отступ и с клавиатуры не дойти до «Ссылаются сюда».
    // Esc, которым закрыли меню, не считается (меню отменяют событие раньше нас).
    let leave = false;
    const key = (event: KeyboardEvent) => {
      if (event.key === 'Escape') leave = !event.defaultPrevented;
      else if (event.key !== 'Tab' && event.key !== 'Shift') leave = false;
    };
    const stay = () => {
      leave = false;
    };
    const stopRoot = editor.registerRootListener((root, previous) => {
      previous?.removeEventListener('keydown', key);
      previous?.removeEventListener('pointerdown', stay);
      previous?.removeEventListener('focus', stay);
      root?.addEventListener('keydown', key);
      root?.addEventListener('pointerdown', stay);
      root?.addEventListener('focus', stay);
    });
    const stopTab = editor.registerCommand(
      KEY_TAB_COMMAND,
      (event) => {
        if (leave) return false;
        const blocks = $selectedBlocks();
        if (!blocks.length) return false;
        event.preventDefault();
        blocks.forEach((block) => block.setIndent(block.getIndent() + (event.shiftKey ? -1 : 1)));
        return true;
      },
      COMMAND_PRIORITY_HIGH,
    );
    const stopEnter = editor.registerCommand(
      KEY_ENTER_COMMAND,
      (event) => {
        if (event?.shiftKey) return false;
        const selected = $getSelection();
        if (!$isRangeSelection(selected) || !selected.isCollapsed()) return false;
        const block = selected.anchor.getNode().getTopLevelElement();
        if (!$isBlockNode(block)) return false;
        if (block.getKind() === 'p' && /^`{3}$/.test(block.getTextContent())) {
          event?.preventDefault();
          block.clear().setKind('code').selectStart();
          return true;
        }
        if (block.getKind() === 'code' && block.getTextContent() !== '') {
          event?.preventDefault();
          selected.insertLineBreak();
          return true;
        }
        if (block.getTextContent() !== '' || block.getKind() === 'p') return false;
        event?.preventDefault();
        block.setKind('p').setIndent(0).setChecked(false);
        return true;
      },
      COMMAND_PRIORITY_HIGH,
    );
    return () => {
      stopRoot();
      stopTab();
      stopEnter();
    };
  }, [editor]);

  useEffect(() => {
    const root = editor.getRootElement();
    if (!root) return;
    const key = (event: KeyboardEvent) => {
      if (!slash) return;
      if (event.key === 'Escape') {
        setSlash(null);
        event.preventDefault();
        event.stopPropagation();
        return;
      }
      if (!items.length) return;
      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        setActive(
          (value) => (value + (event.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length,
        );
      } else if (event.key === 'Enter') pick(items[Math.min(active, items.length - 1)]!.kind);
      else return;
      event.preventDefault();
      event.stopPropagation();
    };
    root.addEventListener('keydown', key, true);
    return () => root.removeEventListener('keydown', key, true);
  }, [editor, slash, items, active, pick]);

  useEffect(() => {
    const row = menu.current?.querySelector<HTMLElement>('[aria-selected="true"]');
    if (row) highlight.to(row.offsetTop, row.offsetHeight);
  }, [active, slash?.query, highlight.to]);

  useEffect(() => {
    const viewport = window.visualViewport;
    const place = () => {
      // При открытой клавиатуре панель привязана к нижнему краю видимой области.
      bar.current?.style.setProperty(
        '--docs-keyboard',
        `${Math.max(
          0,
          window.innerHeight -
            (viewport?.height ?? window.innerHeight) -
            (viewport?.offsetTop ?? 0),
        )}px`,
      );
    };
    place();
    viewport?.addEventListener('resize', place);
    viewport?.addEventListener('scroll', place);
    return () => {
      viewport?.removeEventListener('resize', place);
      viewport?.removeEventListener('scroll', place);
    };
  }, [wide]);

  const format = (value: TextFormatType) => {
    editor.dispatchCommand(FORMAT_TEXT_COMMAND, value);
    editor.focus();
  };
  // Нажатие на панель не уводит фокус из текста.
  const keepFocus = (event: ReactMouseEvent) => event.preventDefault();
  const indent = (step: number) =>
    editor.update(() =>
      $selectedBlocks().forEach((block) => block.setIndent(block.getIndent() + step)),
    );
  const blockTools = (
    <div className="docs-block-tools" role="toolbar" aria-label="Блоки">
      {BLOCKS.map((block) => (
        <Button
          key={block.kind}
          size="sm"
          variant="quiet"
          onClick={() => apply(editor, block.kind, false)}
        >
          {block.label}
        </Button>
      ))}
      <Button size="sm" variant="quiet" onClick={() => draw(false)}>
        Рисунок
      </Button>
      <Button size="sm" dot={false} aria-label="Уменьшить отступ" onClick={() => indent(-1)}>
        Отступ −
      </Button>
      <Button size="sm" dot={false} aria-label="Увеличить отступ" onClick={() => indent(1)}>
        Отступ +
      </Button>
    </div>
  );
  const formatTools = (
    <Presence show={selection && focused} className="docs-format-wrap">
      <div
        className="docs-format-tools"
        role="toolbar"
        aria-label="Формат текста"
        style={{ transform: `translateY(${formatY}px)` }}
      >
        <Button size="sm" variant="quiet" onClick={() => format('bold')}>
          Жирный
        </Button>
        <Button size="sm" variant="quiet" onClick={() => format('italic')}>
          Курсив
        </Button>
        <Button size="sm" variant="quiet" onClick={() => format('strikethrough')}>
          Зачёркнутый
        </Button>
        <Button size="sm" variant="quiet" onClick={() => format('code')}>
          Код
        </Button>
      </div>
    </Presence>
  );
  return (
    <>
      {drawing && (
        <InkPicker
          open={drawing.open}
          onClose={() => setDrawing({ ...drawing, open: false })}
          onPick={(id) => {
            insertDrawing(editor, drawing.after, id);
            setDrawing({ ...drawing, open: false });
          }}
        />
      )}
      {todos.map((todo) =>
        createPortal(
          <Check
            checked={todo.checked}
            onChange={(checked) =>
              editor.update(() => {
                const block = $getNodeByKey(todo.key);
                if ($isBlockNode(block)) block.setChecked(checked);
              })
            }
          >
            <span className="q-sr">Выполнено: {todo.label || 'Пустой пункт'}</span>
          </Check>,
          todo.target,
          todo.key,
        ),
      )}
      <Presence show={!!slash && items.length > 0} className="docs-slash-wrap">
        <div
          ref={menu}
          className="docs-slash"
          role="listbox"
          aria-label="Вид блока"
          style={{ transform: `translate(${slash?.x ?? 0}px, ${slash?.y ?? 0}px)` }}
        >
          {highlight.node}
          {items.map((block, index) => (
            <div
              role="option"
              aria-selected={index === Math.min(active, items.length - 1)}
              key={block.kind}
            >
              <Button
                variant="quiet"
                onMouseDown={(event) => event.preventDefault()}
                onMouseEnter={(event) => {
                  setActive(index);
                  highlight.to(event.currentTarget.offsetTop, 44);
                }}
                onClick={() => pick(block.kind)}
              >
                {block.label}
              </Button>
            </div>
          ))}
        </div>
      </Presence>
      {wide ? (
        <div className="docs-tools" onMouseDown={keepFocus}>
          {formatTools}
        </div>
      ) : (
        // Портал: у .screen есть transform, и fixed внутри него считался бы от экрана раздела.
        createPortal(
          <div ref={bar} className="docs-tools-layer">
            <Presence show={focused} className="docs-tools">
              <div className="docs-tools-in" onMouseDown={keepFocus}>
                {blockTools}
                {formatTools}
              </div>
            </Presence>
          </div>,
          document.body,
        )
      )}
    </>
  );
}
