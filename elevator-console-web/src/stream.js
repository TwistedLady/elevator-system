const FIRST_DELAY_MS = 1000;
const MAX_DELAY_MS = 30000;

export function openStream(url, { onOpen, onError, onMessage }) {
  let delay = FIRST_DELAY_MS;
  const connect = () => {
    const source = new EventSource(url);
    source.onopen = () => {
      delay = FIRST_DELAY_MS;
      onOpen();
    };
    source.onerror = () => {
      onError();
      if (source.readyState !== EventSource.CLOSED) return;
      setTimeout(connect, delay);
      delay = Math.min(delay * 2, MAX_DELAY_MS);
    };
    source.onmessage = onMessage;
  };
  connect();
}
