import { useCallback, useEffect, useRef, useState } from 'react';
import { api, type HealthReport } from '../api/client';

const pollInterval = 5_000;

export function useHealthReport(active: boolean) {
  const [health, setHealth] = useState<HealthReport | null>(null);
  const mounted = useRef(false);
  const pending = useRef<{ controller: AbortController; result: Promise<void> } | null>(null);

  // A completed mutation needs a newer snapshot. Polls and manual refreshes
  // can otherwise wait for the same request, even on a slow connection.
  const loadHealth = useCallback((afterChange = false): Promise<void> => {
    if (!mounted.current) return Promise.resolve();
    if (pending.current) {
      if (!afterChange) return pending.current.result;
      pending.current.controller.abort();
    }
    const controller = new AbortController();
    const result = api.health(controller.signal).then(report => {
      if (!controller.signal.aborted) setHealth(report);
    }).catch(error => {
      if (!controller.signal.aborted) throw error;
    }).finally(() => {
      if (pending.current?.controller === controller) pending.current = null;
    });
    pending.current = { controller, result };
    return result;
  }, []);

  useEffect(() => {
    mounted.current = true;
    // The model settings page also uses the current index rebuild status.
    loadHealth().catch(() => {});
    return () => {
      mounted.current = false;
      pending.current?.controller.abort();
      pending.current = null;
    };
  }, [loadHealth]);

  useEffect(() => {
    if (!active) return;
    let timer: number | undefined;
    const poll = () => {
      if (!document.hidden) loadHealth().catch(() => {});
    };
    const visibilityChanged = () => {
      window.clearInterval(timer);
      if (!document.hidden) {
        poll();
        timer = window.setInterval(poll, pollInterval);
      }
    };
    visibilityChanged();
    document.addEventListener('visibilitychange', visibilityChanged);
    return () => {
      document.removeEventListener('visibilitychange', visibilityChanged);
      window.clearInterval(timer);
    };
  }, [active, loadHealth]);

  return { health, loadHealth };
}
