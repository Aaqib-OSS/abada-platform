import { describe, expect, it } from 'vitest';
import { formatWhen } from './instanceFormat';

describe('formatWhen', () => {
  it('shows the year only when it is not the current one', () => {
    expect(formatWhen('2099-06-15T09:00:00Z')).toContain('2099');
    const now = new Date();
    expect(formatWhen(now.toISOString())).not.toContain(String(now.getFullYear()));
  });
});
