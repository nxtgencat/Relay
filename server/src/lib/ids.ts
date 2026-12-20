/** New sortable unique id (UUIDv7) for rows, events, and correlation ids. */
export function newId(): string {
  return Bun.randomUUIDv7();
}
