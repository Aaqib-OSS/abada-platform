import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { StartTriggerDTO } from '@/api/startTriggers';
import { buttons, click, render } from '@/test/render';
import { StartTriggersPanel } from './StartTriggersPanel';

const api = vi.hoisted(() => ({ list: vi.fn(), setPaused: vi.fn() }));
vi.mock('@/api/startTriggers', () => ({ StartTriggerAPI: api }));

const trigger = (patch: Partial<StartTriggerDTO>): StartTriggerDTO => ({
  id: 't', processKey: 'invoice_reminder', type: 'TIMER', paused: false, ...patch,
});
const settle = () => act(async () => { for (let i = 0; i < 4; i += 1) await Promise.resolve(); });
const button = (container: Element, label: string) => buttons(container).find((item) => item.textContent?.trim() === label);

afterEach(() => { vi.clearAllMocks(); document.body.innerHTML = ''; });

describe('automatic starts', () => {
  it('says what starts each process, when it runs next and why the last start failed', async () => {
    api.list.mockResolvedValue([
      trigger({ id: 'a', cron: '0 8 * * MON-FRI', timezone: 'Europe/Paris', nextStartAt: '2027-01-04T07:00:00Z', remainingStarts: 3 }),
      trigger({ id: 'b', type: 'MESSAGE', processKey: 'order_warehouse', messageName: 'order.placed' }),
      trigger({ id: 'c', at: '2026-01-01', nextStartAt: null, lastError: 'no AI provider' }),
    ]);
    const container = render(<StartTriggersPanel projectId="p" canPause={false} />);
    await settle();
    expect(container.textContent).toContain('Cron 0 8 * * MON-FRI (Europe/Paris)');
    expect(container.textContent).toContain('3 left');
    expect(container.textContent).toContain('Message order.placed');
    expect(container.textContent).toContain('Ended: no start left');
    expect(container.textContent).toContain('Last start failed: no AI provider');
    expect(button(container, 'Pause')).toBeUndefined();
  });

  it('pauses and resumes for an operator, and opens the last instance', async () => {
    const running = trigger({ every: 'PT1H', nextStartAt: '2027-01-04T07:00:00Z', lastStartedAt: '2027-01-04T06:00:00Z', lastInstanceId: 'i1' });
    api.list.mockResolvedValue([running]);
    api.setPaused.mockResolvedValueOnce({ ...running, paused: true, nextStartAt: null });
    const open = vi.fn();
    const container = render(<StartTriggersPanel projectId="p" canPause onOpenInstance={open} />);
    await settle();
    click(button(container, 'open')!);
    expect(open).toHaveBeenCalledWith('i1');
    click(button(container, 'Pause')!);
    await settle();
    expect(api.setPaused).toHaveBeenCalledWith('p', 't', true);
    expect(container.textContent).toContain('Paused');
    api.setPaused.mockRejectedValueOnce(new Error('Forbidden'));
    click(button(container, 'Resume')!);
    await settle();
    expect(container.querySelector('[role=alert]')?.textContent).toBe('Forbidden');
  });

  it('explains how to add one when there is none', async () => {
    api.list.mockResolvedValue([]);
    const container = render(<StartTriggersPanel projectId="p" canPause />);
    await settle();
    expect(container.textContent).toContain('No process starts by itself yet');
  });
});
