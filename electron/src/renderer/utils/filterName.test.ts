import { expect, it } from 'vitest'
import { filterName } from './filterName'

it('only keeps what the Java app accepts in a name', () => {
  expect(filterName('Mike_42')).toBe('Mike_42')
  expect(filterName('#my chännel 👋-x\n')).toBe('mychnnelx')
})
