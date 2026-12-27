import React, { useEffect, useId, useRef, useState } from 'react';
import { ChevronDown, KeyRound, LogOut, UserPen } from 'lucide-react';
import { AnimatePresence, m } from 'motion/react';
import { getUserFromToken, keycloak, openAccountAction } from '@/auth/keycloakClient';
import { enterExit, useMotionVariants } from '@/lib/motion';

const itemClass = 'flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-xs text-linen hover:bg-mocha-hover focus:bg-mocha-hover focus:outline-none';

/**
 * Who is signed in, and what they can do with their own account. The profile
 * and the password are edited on the identity provider's pages, so Studio
 * never handles a password; the user comes back to Studio afterwards.
 */
export const UserMenu: React.FC = () => {
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const menu = useRef<HTMLDivElement>(null);
  const menuId = useId();
  const variants = useMotionVariants(enterExit);

  const items = () => [...(menu.current?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]') ?? [])];

  useEffect(() => {
    if (!open) return;
    items()[0]?.focus();
    const onPointer = (event: PointerEvent) => {
      if (!root.current?.contains(event.target as Node)) setOpen(false);
    };
    // Capture: the canvas stops pointer events before they reach the window.
    window.addEventListener('pointerdown', onPointer, true);
    return () => window.removeEventListener('pointerdown', onPointer, true);
  }, [open]);

  const user = getUserFromToken(keycloak.tokenParsed);
  if (!user) return null;
  const fullName = keycloak.tokenParsed?.name;

  const onMenuKey = (event: React.KeyboardEvent) => {
    if (event.key === 'Escape') {
      event.stopPropagation();
      setOpen(false);
      trigger.current?.focus();
      return;
    }
    if (event.key === 'Tab') return void setOpen(false);
    const all = items();
    const index = all.indexOf(document.activeElement as HTMLButtonElement);
    const next = event.key === 'ArrowDown' ? (index + 1) % all.length
      : event.key === 'ArrowUp' ? (index - 1 + all.length) % all.length
        : event.key === 'Home' ? 0
          : event.key === 'End' ? all.length - 1 : null;
    if (next === null) return;
    event.preventDefault();
    all[next]?.focus();
  };

  return (
    <div ref={root} className="relative shrink-0">
      <button
        ref={trigger}
        type="button"
        data-cuelume-tap
        data-cuelume-emphasis="subtle"
        aria-haspopup="menu"
        aria-expanded={open}
        aria-controls={open ? menuId : undefined}
        aria-label={`Account of ${user.username}`}
        title={user.username}
        onClick={() => setOpen(!open)}
        className={`flex h-8 items-center gap-1.5 rounded-lg border border-hairline pl-1 pr-2 text-xs font-medium transition-all hover:bg-mocha-hover hover:text-linen ${
          open ? 'bg-mocha-hover text-linen' : 'bg-charcoal text-sand'}`}
      >
        <span aria-hidden="true" className="flex h-6 w-6 items-center justify-center rounded-md bg-amethyst text-[11px] font-semibold uppercase text-white">
          {user.username.charAt(0)}
        </span>
        <span className="max-w-[120px] truncate">{user.username}</span>
        <ChevronDown aria-hidden="true" className={`h-3 w-3 shrink-0 transition-transform ${open ? 'rotate-180' : ''}`} />
      </button>

      <AnimatePresence>
        {open && (
          <m.div variants={variants} initial="initial" animate="enter" exit="exit"
            className="absolute right-0 top-full z-[var(--elevation-drawer)] mt-2 w-60 rounded-xl border border-hairline bg-mocha p-1.5 shadow-warm-lg">
            <div className="mb-1.5 border-b border-hairline px-2 pb-2 pt-1">
              <p className="truncate text-xs font-semibold text-linen">{fullName || user.username}</p>
              {user.email && <p className="mt-0.5 truncate text-[11px] text-sand">{user.email}</p>}
            </div>
            <div ref={menu} id={menuId} role="menu" aria-label="Account" onKeyDown={onMenuKey}>
              <button type="button" role="menuitem" data-cuelume-tap onClick={() => void openAccountAction('UPDATE_PROFILE')} className={itemClass}>
                <UserPen aria-hidden="true" className="h-3.5 w-3.5 text-sand" />Edit profile
              </button>
              <button type="button" role="menuitem" data-cuelume-tap onClick={() => void openAccountAction('UPDATE_PASSWORD')} className={itemClass}>
                <KeyRound aria-hidden="true" className="h-3.5 w-3.5 text-sand" />Change password
              </button>
              <div role="separator" className="my-1.5 h-px bg-hairline" />
              <button type="button" role="menuitem" data-cuelume-tap="close"
                onClick={() => void keycloak.logout({ redirectUri: window.location.origin })} className={itemClass}>
                <LogOut aria-hidden="true" className="h-3.5 w-3.5 text-sand" />Sign out
              </button>
            </div>
          </m.div>
        )}
      </AnimatePresence>
    </div>
  );
};
