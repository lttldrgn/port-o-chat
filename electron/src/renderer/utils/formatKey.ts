/** Formats a key in hex the same way as the Java app, so that users can compare them. */
export function formatKey(key: string): string {
  const groups = key.toUpperCase().match(/.{1,4}/g) ?? []
  const lines: string[] = []
  for (let i = 0; i < groups.length; i += 8) lines.push(groups.slice(i, i + 8).join(' '))
  return lines.join('\n')
}
