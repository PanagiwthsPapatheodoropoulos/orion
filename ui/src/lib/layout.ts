import dagre from "@dagrejs/dagre";

const NODE_W = 176;   // must match .orion-svc in polish.css
const NODE_H = 42;

export function layoutGraph(
  nodeIds: string[],
  edges: { source: string; target: string }[],
) {
  const g = new dagre.graphlib.Graph();
  g.setGraph({ rankdir: "LR", nodesep: 18, ranksep: 56, marginx: 10, marginy: 10 });
  g.setDefaultEdgeLabel(() => ({}));
  nodeIds.forEach((id) => g.setNode(id, { width: NODE_W, height: NODE_H }));
  const known = new Set(nodeIds);
  edges
    .filter((e) => known.has(e.source) && known.has(e.target))
    .forEach((e) => g.setEdge(e.source, e.target));
  dagre.layout(g);
  const positions: Record<string, { x: number; y: number }> = {};
  nodeIds.forEach((id) => {
    const n = g.node(id);
    positions[id] = { x: n.x - NODE_W / 2, y: n.y - NODE_H / 2 };
  });
  return positions;
}
