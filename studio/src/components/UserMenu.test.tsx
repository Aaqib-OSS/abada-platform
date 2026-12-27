import { act } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { keycloak, takeAccountActionStatus } from '@/auth/keycloakClient';
import { UserMenu } from './UserMenu';
import { byLabel, click, render } from '@/test/render';

const session = keycloak as { tokenParsed?: unknown };
const trigger = (container: Element) => byLabel<HTMLButtonElement>(container, 'Account of alice');
const items = (container: Element) => [...container.querySelectorAll<HTMLButtonElement>('[role="menuitem"]')];
const item = (container: Element, name: string) => items(container).find((button) => button.textContent === name)!;
const press = (key: string) => act(() => {
  document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }));
});

let login: ReturnType<typeof vi.spyOn>;
let logout: ReturnType<typeof vi.spyOn>;

beforeEach(() => {
  session.tokenParsed = { sub: 'alice-sub', preferred_username: 'alice', name: 'Alice Martin', email: 'alice@abada.io' };
  login = vi.spyOn(keycloak, 'login').mockResolvedValue();
  logout = vi.spyOn(keycloak, 'logout').mockResolvedValue();
});
afterEach(() => {
  document.body.innerHTML = '';
  session.tokenParsed = undefined;
  vi.restoreAllMocks();
});

describe('UserMenu', () => {
  it('shows the username, and Sign out only once the menu is open', () => {
    const container = render(<UserMenu />);
    expect(trigger(container).textContent).toContain('alice');
    expect(container.textContent).not.toContain('Sign out');

    click(trigger(container));

    expect(trigger(container).getAttribute('aria-expanded')).toBe('true');
    expect(container.textContent).toContain('Alice Martin');
    expect(container.textContent).toContain('alice@abada.io');
    click(item(container, 'Sign out'));
    expect(logout).toHaveBeenCalledWith({ redirectUri: window.location.origin });
  });

  it.each([['Edit profile', 'UPDATE_PROFILE'], ['Change password', 'UPDATE_PASSWORD']])(
    '%s opens the identity provider page and returns to Studio', (name, action) => {
      const container = render(<UserMenu />);
      click(trigger(container));
      click(item(container, name));
      expect(login).toHaveBeenCalledWith({ action, redirectUri: window.location.origin });
    });

  it('moves with the arrow keys, and Escape returns to the username', () => {
    const container = render(<UserMenu />);
    click(trigger(container));
    expect(document.activeElement).toBe(item(container, 'Edit profile'));
    press('ArrowUp');
    expect(document.activeElement).toBe(item(container, 'Sign out'));
    press('ArrowDown');
    expect(document.activeElement).toBe(item(container, 'Edit profile'));

    press('Escape');

    expect(trigger(container).getAttribute('aria-expanded')).toBe('false');
    expect(document.activeElement).toBe(trigger(container));
  });

  it('closes when the user clicks elsewhere', () => {
    const container = render(<UserMenu />);
    click(trigger(container));
    act(() => { document.body.dispatchEvent(new MouseEvent('pointerdown', { bubbles: true })); });
    expect(trigger(container).getAttribute('aria-expanded')).toBe('false');
  });
});

describe('takeAccountActionStatus', () => {
  it('reports the outcome of an account page once', () => {
    keycloak.onActionUpdate!('success', 'UPDATE_PROFILE');
    expect(takeAccountActionStatus()).toBe('success');
    expect(takeAccountActionStatus()).toBeNull();
  });
});
