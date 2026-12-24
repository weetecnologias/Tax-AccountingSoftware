import { Component, type ReactNode } from "react";
import { useLocation } from "react-router-dom";
import { EmptyState } from "@/components/common";
import { Button, Card } from "@/components/ui";

class Boundary extends Component<{ children: ReactNode }, { failed: boolean }> {
  state = { failed: false };
  static getDerivedStateFromError() {
    return { failed: true };
  }
  render() {
    if (!this.state.failed) return this.props.children;
    return (
      <Card>
        <EmptyState title="This page could not be shown" description="Your data is safe. Reload the page; if it happens again, tell your administrator which page it was."
          action={<Button variant="secondary" onClick={() => window.location.reload()}>Reload</Button>} />
      </Card>
    );
  }
}

/** A fault on one page must not take the menu and the other pages with it. */
export function PageBoundary({ children }: { children: ReactNode }) {
  const { pathname, search } = useLocation();
  return <Boundary key={pathname + search}>{children}</Boundary>;
}
