/**
 * Removes what can't be typed in the Java app's fields for user and channel
 * names. Otherwise its users couldn't enter a name that was chosen here.
 */
export function filterName(text: string): string {
  return text.replace(/\W/g, '')
}
