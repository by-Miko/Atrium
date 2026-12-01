import { WifiOff, X } from 'lucide-react';
import { useEffect, useState } from 'react';
import type { UIStrings } from '../i18n/translations';

interface OfflineIndicatorProps {
  t: UIStrings;
}

export function OfflineIndicator({ t }: OfflineIndicatorProps) {
  const [isOnline, setIsOnline] = useState(
    typeof navigator !== 'undefined' ? navigator.onLine : true
  );
  const [dismissed, setDismissed] = useState(false);

  useEffect(() => {
    const handleOnline = () => {
      setIsOnline(true);
      setDismissed(false);
    };
    const handleOffline = () => {
      setIsOnline(false);
      setDismissed(false);
    };

    window.addEventListener('online', handleOnline);
    window.addEventListener('offline', handleOffline);

    return () => {
      window.removeEventListener('online', handleOnline);
      window.removeEventListener('offline', handleOffline);
    };
  }, []);

  useEffect(() => {
    if (isOnline || dismissed) return;
    const timer = window.setTimeout(() => {
      setDismissed(true);
    }, 5000);
    return () => window.clearTimeout(timer);
  }, [isOnline, dismissed]);

  if (isOnline || dismissed) return null;

  return (
    <div
      role="status"
      className="fixed bottom-24 left-1/2 z-40 flex max-w-[92vw] -translate-x-1/2 items-center gap-2 rounded-full border border-amber-400/35 bg-amber-950/90 px-3.5 py-2 text-xs font-medium text-amber-100 shadow-xl backdrop-blur-xl"
    >
      <WifiOff className="h-3.5 w-3.5 shrink-0 text-amber-300" />
      <span className="truncate">{t.offlineMessage}</span>
      <button
        type="button"
        onClick={() => setDismissed(true)}
        aria-label="Dismiss offline notice"
        className="ml-1 inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-amber-200/80 transition hover:bg-amber-400/20 hover:text-amber-50"
      >
        <X className="h-3 w-3" />
      </button>
    </div>
  );
}