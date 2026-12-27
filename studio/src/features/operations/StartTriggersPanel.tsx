import React, { useCallback, useEffect, useState } from 'react';
import { Clock, Loader2, Mail, Pause, Play } from 'lucide-react';
import { StartTriggerAPI, type StartTriggerDTO } from '@/api/startTriggers';
import { formatWhen, humanize } from '@/lib/run/instanceFormat';

/** What starts it, in words: `Message order.placed`, `Every PT2H`, `Cron 0 8 * * MON-FRI (Europe/Paris)`. */
export const describeTrigger = (trigger: StartTriggerDTO): string => {
  if (trigger.type === 'MESSAGE') return `Message ${trigger.messageName}`;
  const zone = trigger.timezone ? ` (${trigger.timezone})` : '';
  if (trigger.cron) return `Cron ${trigger.cron}${zone}`;
  if (trigger.every) return `Every ${trigger.every}`;
  return `Once at ${trigger.at}${zone}`;
};

const nextText = (trigger: StartTriggerDTO): string => {
  if (trigger.paused) return 'Paused';
  if (trigger.type === 'MESSAGE') return 'Starts when the message arrives';
  if (!trigger.nextStartAt) return 'Ended: no start left';
  const left = trigger.remainingStarts;
  return `Next start ${formatWhen(trigger.nextStartAt)}${left ? ` · ${left} left` : ''}`;
};

/** What starts the project's processes without a person, when each schedule runs next, and a pause for each. */
export const StartTriggersPanel: React.FC<{
  projectId?: string;
  /** Operator or owner; the engine still enforces it. */
  canPause: boolean;
  onOpenInstance?: (instanceId: string) => void;
}> = ({ projectId, canPause, onOpenInstance }) => {
  const [triggers, setTriggers] = useState<StartTriggerDTO[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);

  const load = useCallback(async () => {
    if (!projectId) return;
    try {
      setTriggers(await StartTriggerAPI.list(projectId));
      setError(null);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : 'Automatic starts could not be loaded');
    }
  }, [projectId]);

  useEffect(() => { void load(); }, [load]);

  const toggle = async (trigger: StartTriggerDTO) => {
    if (!projectId) return;
    setBusy(trigger.id);
    try {
      const changed = await StartTriggerAPI.setPaused(projectId, trigger.id, !trigger.paused);
      setTriggers((list) => list?.map((item) => (item.id === changed.id ? changed : item)) ?? null);
      setError(null);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : 'The change failed');
    } finally {
      setBusy(null);
    }
  };

  if (!triggers && !error) return <Loader2 className="h-4 w-4 animate-spin text-sand" aria-label="Loading" />;
  return (
    <div className="space-y-3">
      {error && <p role="alert" className="text-[11px] text-desert-rose">{error}</p>}
      {triggers?.length === 0 && (
        <p className="text-xs leading-relaxed text-sand">
          No process starts by itself yet. Select the Start step of a process in the designer, add a message or a schedule, then deploy.
        </p>
      )}
      <ul className="space-y-1.5">
        {triggers?.map((trigger) => {
          const Icon = trigger.type === 'MESSAGE' ? Mail : Clock;
          const lastInstance = trigger.lastInstanceId;
          return (
            <li key={trigger.id} className="space-y-1 rounded-lg border border-hairline px-3 py-2 text-[11px] text-linen">
              <div className="flex items-center gap-2">
                <Icon className="h-3.5 w-3.5 shrink-0 text-saffron" aria-hidden="true" />
                <span className="font-semibold">{humanize(trigger.processKey)}</span>
                <span className="truncate font-mono text-sand">{describeTrigger(trigger)}</span>
                {canPause && (
                  <button type="button" disabled={busy === trigger.id} onClick={() => void toggle(trigger)}
                    className="ml-auto inline-flex shrink-0 items-center gap-1 text-saffron hover:underline disabled:opacity-50">
                    {trigger.paused ? <><Play className="h-3 w-3" /> Resume</> : <><Pause className="h-3 w-3" /> Pause</>}
                  </button>
                )}
              </div>
              <div className="flex flex-wrap gap-x-3 text-sand">
                <span className={trigger.paused ? 'text-saffron' : undefined}>{nextText(trigger)}</span>
                {trigger.lastStartedAt && (
                  <span>
                    Last start {formatWhen(trigger.lastStartedAt)}
                    {lastInstance && onOpenInstance && (
                      <button type="button" onClick={() => onOpenInstance(lastInstance)} className="ml-1 text-amethyst hover:underline">open</button>
                    )}
                  </span>
                )}
              </div>
              {trigger.lastError && <p className="text-desert-rose">Last start failed: {trigger.lastError}</p>}
            </li>
          );
        })}
      </ul>
    </div>
  );
};
