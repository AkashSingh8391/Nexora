import { Component, type ErrorInfo, type ReactNode } from 'react';
import { Button, ErrorPage } from '@/components/ui';

/**
 * Whole-app 500 state. Any render error (including a bad response shape from
 * the API that crashes a page) lands here with a "try again" that re-mounts
 * the tree and a "sign out" that clears the session and restarts clean.
 */
export default class ErrorBoundary extends Component<{ children: ReactNode }, { hasError: boolean }> {
  state = { hasError: false };

  static getDerivedStateFromError(): { hasError: boolean } {
    return { hasError: true };
  }

  componentDidCatch(error: unknown, info: ErrorInfo) {
    // No external telemetry wired in Sprint 2 — keep it in the console for now.
    console.error('Uncaught render error:', error, info.componentStack);
  }

  render() {
    if (!this.state.hasError) return this.props.children;
    return (
      <ErrorPage
        code="500"
        title="Something went wrong"
        body="An unexpected error stopped the app. Your data is safe — retry, or sign out and back in."
        tag="INTERNAL_ERROR"
        primary={
          <Button
            variant="primary"
            onClick={() => {
              this.setState({ hasError: false });
              window.location.reload();
            }}
          >
            Try again
          </Button>
        }
        secondary={
          <Button
            variant="ghost"
            onClick={() => {
              try {
                localStorage.removeItem('nexora-auth');
              } catch {
                /* ignore */
              }
              window.location.assign('/login');
            }}
          >
            Sign out
          </Button>
        }
      />
    );
  }
}
