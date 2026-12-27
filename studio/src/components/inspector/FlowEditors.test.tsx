import React from 'react';
import { describe, expect, it, vi } from 'vitest';
import { byLabel, buttons, click, render, type } from '@/test/render';
import { createNode } from '@/features/designer/nodes/nodeCatalog';
import type { WorkflowNode } from '@/types';
import { CatchEventEditor, StartEventEditor } from './FlowEditors';
import { MessageSendEditor } from './WorkEditors';
import type { NodeEditorProps } from './nodeEditor';

/** Mounts an editor that keeps what it saves, like the designer does. */
const mount = (Editor: React.FC<NodeEditorProps>, initial: WorkflowNode) => {
  let current = initial;
  const Host: React.FC = () => {
    const [node, setNode] = React.useState(initial);
    current = node;
    return <Editor node={node} nodes={[node]} issues={[]} update={setNode} routeTo={vi.fn()} commitWithRoutes={vi.fn()} />;
  };
  const container = render(<Host />);
  return { container, node: () => current };
};
const button = (container: Element, label: string) => buttons(container).find((item) => item.textContent?.trim() === label)!;
const at = { x: 0, y: 0 };

describe('automatic starts of the start step', () => {
  it('adds a message and a schedule, changes the kind and removes them', () => {
    const { container, node } = mount(StartEventEditor, createNode('start', 'start', at));
    click(button(container, 'On a message'));
    type(byLabel(container, 'Message name of start 1'), 'order.placed');
    click(button(container, 'On a schedule'));
    type(byLabel(container, 'Time zone of start 2'), 'Europe/Paris');
    type(byLabel(container, 'Number of starts of start 2'), '3');
    expect(node().startTriggers).toEqual([{ message: 'order.placed' }, { every: 'P1D', timezone: 'Europe/Paris', times: 3 }]);
    type(byLabel(container, 'Kind of start 2'), 'cron');
    expect(node().startTriggers![1]).toEqual({ cron: '0 8 * * MON-FRI', timezone: 'Europe/Paris' });
    click(byLabel(container, 'Remove start 1'));
    click(byLabel(container, 'Remove start 1'));
    expect(node().startTriggers).toBeUndefined();
  });
});

describe('timer', () => {
  it('waits for a duration, a date in a time zone or the next calendar match', () => {
    const { container, node } = mount(CatchEventEditor, createNode('timer', 'wait', at));
    expect(byLabel(container, 'Time zone')).toBeNull();
    type(byLabel(container, 'Timer kind'), 'at');
    type(byLabel(container, 'Wait'), '${due_date}');
    type(byLabel(container, 'Time zone'), 'Europe/Paris');
    expect(node().catchEventConfig).toEqual({ definitionRef: '${due_date}', timer: 'at', timezone: 'Europe/Paris' });
    type(byLabel(container, 'Timer kind'), 'duration');
    expect(node().catchEventConfig).toEqual({ definitionRef: 'PT1H' });
  });
});

describe('message to send', () => {
  it('edits the name, the key and the variables', () => {
    const { container, node } = mount(MessageSendEditor, createNode('message-send', 'send', at));
    type(byLabel(container, 'Message name'), 'order.placed');
    type(byLabel(container, 'Key of the receiver'), '${order_id}');
    click(button(container, 'Add a variable'));
    type(byLabel(container, 'Variable 1'), 'amount');
    type(byLabel(container, 'Expression of variable 1'), '${total}');
    expect(node().messageSendConfig).toEqual({ message: 'order.placed', correlationKey: '${order_id}', variables: { amount: '${total}' } });
    click(button(container, 'Add a variable'));
    type(byLabel(container, 'Variable 2'), 'amount');
    expect(node().messageSendConfig!.variables).toEqual({ amount: '${total}', '': '' });
    click(byLabel(container, 'Remove variable 2'));
    click(byLabel(container, 'Remove variable 1'));
    expect(node().messageSendConfig!.variables).toBeUndefined();
  });
});
