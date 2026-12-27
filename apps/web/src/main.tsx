import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { QueryClientProvider } from '@tanstack/react-query';
import { RouterProvider } from '@tanstack/react-router';
import { LookProvider, ToastHost } from '@qubite/ui';
import '@qubite/ui/styles.css';
import { queryClient, watchAccount } from './account';
import { androidApp } from './app/android';
import { router } from './router';
import './styles.css';

// Смена вошедшего (вход, выход, другая вкладка) очищает данные прежнего аккаунта.
watchAccount();
if (androidApp()) {
  // Приложение открывает раздел без перезагрузки сайта.
  window.qubiteGo = (href) => void router.navigate({ href });
  // И держит копию сайта на планшете: без сети он открывается как обычно.
  if (import.meta.env.PROD) void navigator.serviceWorker?.register('/sw.js?offline');
}

const root = document.getElementById('root');
if (!root) throw new Error('нет элемента #root');

createRoot(root).render(
  <StrictMode>
    <LookProvider>
      <QueryClientProvider client={queryClient}>
        <ToastHost>
          <RouterProvider router={router} />
        </ToastHost>
      </QueryClientProvider>
    </LookProvider>
  </StrictMode>,
);
