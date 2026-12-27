import React, { act } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { NewWorkflowModal } from './NewWorkflowModal';
import { buttons, click, render, type } from '@/test/render';
import type { WorkflowFile } from '@/types';

const APL = `version: abada.io/v1
metadata:
  key: complaint_reply
  name: Complaint reply
flow:
  entry: start
  nodes:
    - id: start
      type: webhook
      next: done
    - id: done
      type: end
`;

function typeArea(area: HTMLTextAreaElement, value: string) {
  act(() => {
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(area, value);
    area.dispatchEvent(new Event('input', { bubbles: true }));
  });
}

const press = (container: Element, label: string) =>
  click(buttons(container).find((button) => button.textContent?.includes(label))!);

function create(mode: string, fileName: string, source?: string): WorkflowFile {
  const onCreate = vi.fn();
  const container = render(<NewWorkflowModal isOpen onClose={vi.fn()} onCreateWorkflow={onCreate} />);
  press(container, mode);
  if (source) typeArea(container.querySelector('textarea')!, source);
  type(container.querySelector('input[placeholder="e.g. international_trade_clearance"]') as HTMLInputElement, fileName);
  press(container, 'Create Process');
  expect(onCreate).toHaveBeenCalledOnce();
  return onCreate.mock.calls[0][0];
}

describe('new process', () => {
  it('keeps the pasted process name and stores the file name apart', () => {
    const workflow = create('Paste APL', 'complaint_reply', APL);
    expect(workflow.name).toBe('Complaint reply');
    expect(workflow.fileName).toBe('complaint_reply.apl.yaml');
    expect(workflow.processKey).toBe('complaint_reply');
  });

  it('names an empty process after its file, without the extension', () => {
    const workflow = create('Empty APL', 'claims_intake');
    expect(workflow.name).toBe('claims_intake');
    expect(workflow.fileName).toBe('claims_intake.apl.yaml');
  });
});

describe('BPMN import', () => {
  const bpmn = (step: string) => `<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"
    xmlns:camunda="http://camunda.org/schema/1.0/bpmn"><process id="p" name="Claims"><startEvent id="a"/>${step}<endEvent id="b"/>
    <sequenceFlow id="f1" sourceRef="a" targetRef="s"/><sequenceFlow id="f2" sourceRef="s" targetRef="b"/></process></definitions>`;

  async function choose(step: string) {
    const onCreate = vi.fn();
    const container = render(<NewWorkflowModal isOpen onClose={vi.fn()} onCreateWorkflow={onCreate} />);
    press(container, 'Import BPMN');
    const input = container.querySelector('input[type="file"]') as HTMLInputElement;
    Object.defineProperty(input, 'files', { value: [new File([bpmn(step)], 'claims.bpmn')] });
    act(() => { input.dispatchEvent(new Event('change', { bubbles: true })); });
    await vi.waitFor(async () => {
      await act(async () => { await new Promise((resolve) => setTimeout(resolve, 5)); });
      expect(container.textContent).toContain('claims.bpmn');
    });
    press(container, 'Create Process');
    return { container, onCreate };
  }

  it('creates the process at once when everything was imported', async () => {
    const { onCreate } = await choose('<userTask id="s" camunda:candidateGroups="ops"/>');
    expect(onCreate).toHaveBeenCalledOnce();
  });

  it('lists every refused element and creates nothing', async () => {
    const { container, onCreate } = await choose('<receiveTask id="s" name="Wait"/><manualTask id="m"/>');
    expect([...container.querySelectorAll('[role="alert"] li')].map((item) => item.textContent)).toEqual([
      expect.stringContaining('receiveTask "Wait" (s)'), expect.stringContaining('manualTask (m)')]);
    expect(onCreate).not.toHaveBeenCalled();
  });

  it('shows what needs checking before creating the process', async () => {
    const { container, onCreate } = await choose('<userTask id="s" camunda:assignee="alice"/>');
    expect(container.querySelector('[role="status"]')?.textContent).toContain('alice');
    expect(onCreate).not.toHaveBeenCalled();
    press(container, 'Import anyway');
    expect(onCreate).toHaveBeenCalledOnce();
  });
});
