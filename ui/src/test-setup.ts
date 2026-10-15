// src/test-setup.ts
import "@testing-library/jest-dom/vitest";

// το jsdom δεν υλοποιεί ResizeObserver, που το @xyflow/react το χρειάζεται
class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}

// @ts-expect-error -- global polyfill μόνο για το test environment
global.ResizeObserver = ResizeObserverMock;
