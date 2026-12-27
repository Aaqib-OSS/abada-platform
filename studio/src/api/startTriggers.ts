import { config } from '@/config/runtime';
import { apiError, authenticatedFetch } from '@/api/authenticatedFetch';

/** Something that starts a process without a person, as the engine runs it for the current version. */
export interface StartTriggerDTO {
  id: string;
  processKey: string;
  type: 'MESSAGE' | 'TIMER';
  messageName?: string | null;
  at?: string | null;
  cron?: string | null;
  every?: string | null;
  timezone?: string | null;
  /** Null for a message, a paused trigger and a schedule that has ended. */
  nextStartAt?: string | null;
  remainingStarts?: number | null;
  paused: boolean;
  lastStartedAt?: string | null;
  lastInstanceId?: string | null;
  lastError?: string | null;
  lastErrorAt?: string | null;
}

const url = (projectId: string, path = '') =>
  `${config.apiUrl}/v1/projects/${encodeURIComponent(projectId)}/start-triggers${path}`;

export class StartTriggerAPI {
  static async list(projectId: string): Promise<StartTriggerDTO[]> {
    const response = await authenticatedFetch(url(projectId));
    if (!response.ok) throw await apiError(response);
    return response.json();
  }

  static async setPaused(projectId: string, triggerId: string, paused: boolean): Promise<StartTriggerDTO> {
    const response = await authenticatedFetch(
      url(projectId, `/${encodeURIComponent(triggerId)}/${paused ? 'pause' : 'resume'}`), { method: 'POST' });
    if (!response.ok) throw await apiError(response);
    return response.json();
  }
}
