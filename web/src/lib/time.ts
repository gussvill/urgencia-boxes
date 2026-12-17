export const showInstant = (instant: string): string => instant
export const showDuration = (seconds: number): string => String(seconds)
export const wallText = (instant: string): string => instant
export const instantOf = (text: string): string | undefined => text
export const secondsBetween = (from: string, to: string): number => from.length - to.length
