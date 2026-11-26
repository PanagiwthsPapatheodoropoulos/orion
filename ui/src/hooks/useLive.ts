import { createContext, useContext } from 'react';

export interface LiveState {
  /** true while the WebSocket is open: components then rely on pushes and stop polling */
  connected: boolean;
  /** increments on every REMEDIATION_EVENT */
  remediationSeq: number;
}

export const LiveContext = createContext<LiveState>({ connected: false, remediationSeq: 0 });
export const useLive = () => useContext(LiveContext);
