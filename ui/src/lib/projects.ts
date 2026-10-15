export interface Project {
  id: number; name: string; displayName: string; description?: string; repoPath?: string;
  status: 'ACTIVE' | 'MONITORED' | 'IDLE' | 'ERROR'; services: string[]; createdAt: string; updatedAt: string;
}
export interface ForgetResult {
  overlaysRemoved?: number; next?: string;
  forgotten?: { project: string; services: string[]; findingsRemoved: number; incidentsResolved: string[]; topologyRemoved: number };
}
