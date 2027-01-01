import { expect, it } from 'vitest'
import { formatKey } from './formatKey'

it('formats a key like the Java app', () => {
  expect(formatKey('00112233445566778899aabbccddeeff'.repeat(2))).toBe(
    '0011 2233 4455 6677 8899 AABB CCDD EEFF\n0011 2233 4455 6677 8899 AABB CCDD EEFF'
  )
})
