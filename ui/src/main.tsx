import React from 'react';
import ReactDOM from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import App from './App';
import { UiProvider } from './components/ui/Toaster';
import './index.css';
import './styles/polish.css';

// Production-grade QueryClient:
// - refetchOnWindowFocus: false  → prevents the flood of requests seen when clicking devtools
// - refetchOnReconnect: true     → sensible: refresh stale data after network comes back
// - staleTime: 30s               → topology/incidents don't change every millisecond
// - retry: 1                     → one retry on network error, then fail fast
const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchOnWindowFocus: false,
      refetchOnReconnect: true,
      staleTime: 30_000,
      retry: 1,
    },
  },
});

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <QueryClientProvider client={queryClient}>
      <UiProvider>
        <App />
      </UiProvider>
    </QueryClientProvider>
  </React.StrictMode>
);
