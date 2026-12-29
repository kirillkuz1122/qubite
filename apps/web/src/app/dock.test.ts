import { afterEach, describe, expect, it } from 'vitest';
import { dockOf, loadDock, saveDock } from './dock';

const ALL = ['home', 'today', 'planner', 'docs', 'drive'];
const USUAL = ['home', 'today', 'pult', 'planner'];

describe('набор дока', () => {
  afterEach(() => localStorage.clear());

  it('свой набор переживает перезагрузку, без него — обычный', () => {
    expect(loadDock()).toBeNull();
    expect(dockOf(loadDock(), ALL, USUAL)).toEqual(['home', 'today', 'planner']);
    saveDock(['drive', 'home']);
    expect(dockOf(loadDock(), ALL, USUAL)).toEqual(['drive', 'home']);
  });

  it('чужого и пропавшего раздела в доке нет', () => {
    expect(dockOf(['pult', 'docs', 'docs', 'old'], ALL, USUAL)).toEqual(['docs']);
    expect(dockOf(['pult'], ALL, USUAL)).toEqual(['home', 'today', 'planner']);
  });

  it('испорченная запись не ломает док', () => {
    localStorage.setItem('qubite.dock.v1', '{oops');
    expect(loadDock()).toBeNull();
    localStorage.setItem('qubite.dock.v1', '"home"');
    expect(loadDock()).toBeNull();
    localStorage.setItem('qubite.dock.v1', '["home", 7]');
    expect(loadDock()).toEqual(['home']);
  });
});
