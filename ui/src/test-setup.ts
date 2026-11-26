// src/test-setup.ts
import "@testing-library/jest-dom/vitest";

// jsdom does not implement ResizeObserver, which @xyflow/react requires
class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}

// @ts-expect-error -- test environment polyfill
global.ResizeObserver = ResizeObserverMock;
