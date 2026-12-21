'use strict'

// Plain script so both prototypes still work when opened directly from disk.
const thickness = {
  millimeters(value) {
    const match = /^(\d{1,4}(?:\.\d{1,4})?)\s*(mm|cm)$/i.exec(String(value).trim())
    if (!match) return null
    const factor = match[2].toLowerCase() === 'cm' ? 10 : 1
    // The input has at most four decimal places. Avoid multiplication noise in the reply.
    return Math.round(Number(match[1]) * factor * 10000) / 10000
  },

  fits(mm, min, max) {
    return Number.isFinite(mm) && mm >= min && mm <= max
  },
}
