import { Link } from 'react-router-dom';
import { Button, ErrorPage } from '@/components/ui';

/** In-shell 404 — a signed-in user landed on a path that doesn't exist. */
export default function NotFound() {
  return (
    <ErrorPage
      code="404"
      title="Page not found"
      body="That screen doesn't exist, or you don't have a route to it. Try the Files view or check the URL."
      tag="ROUTE_NOT_FOUND"
      primary={<Link to="/files"><Button variant="primary">Go to Files</Button></Link>}
      secondary={<Link to="/"><Button variant="ghost">Home</Button></Link>}
    />
  );
}
