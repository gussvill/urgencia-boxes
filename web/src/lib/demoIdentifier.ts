import { z } from 'zod'

export const demoIdentifier = z.object({
  identifier: z
    .string()
    .trim()
    .min(1, 'Escribe un identificador de prueba.')
    .regex(/^DEMO-[0-9]{4}$/, 'Escribe DEMO en mayúsculas, un guion y cuatro dígitos.'),
})

export type DemoIdentifier = z.infer<typeof demoIdentifier>
