import { z } from "zod";

/**
 * Comandos que o painel manda para o aparelho em modo "controle". Além de
 * tocar/arrastar a tela (tap/swipe), o painel agora dirige o navegador do
 * aparelho: navegar para uma URL, digitar no campo em foco e voltar/recarregar
 * (modelo "o celular É o navegador" — ver roadmap). Tudo vai pelo mesmo canal
 * session_inputs; o agente já sabe aplicar cada kind (ver WebBrowserController).
 *
 * Base SEM o identificador do aparelho: cada rota adiciona o seu
 * (deviceId no painel autenticado, token no link público) com `.extend(...)`
 * antes de aplicar `deviceInputRefine`.
 */
export const deviceInputBase = z.object({
  kind: z.enum(["tap", "swipe", "navigate", "type", "back", "reload"]),
  // Coordenadas normalizadas (0 a 1); só para tap/swipe.
  x: z.number().min(0).max(1).optional(),
  y: z.number().min(0).max(1).optional(),
  x2: z.number().min(0).max(1).optional(),
  y2: z.number().min(0).max(1).optional(),
  durationMs: z.number().int().positive().max(5000).optional(),
  // Só para "type".
  text: z.string().max(4000).optional(),
  // Só para "navigate".
  url: z.string().trim().min(1).max(2000).optional(),
});

export const deviceInputMessage = "Dados do comando de controle incompletos.";

/** Cada kind exige os seus campos; back/reload não exigem nada. */
export function deviceInputRefine(v: z.infer<typeof deviceInputBase>): boolean {
  switch (v.kind) {
    case "tap":
      return v.x != null && v.y != null;
    case "swipe":
      return v.x != null && v.y != null && v.x2 != null && v.y2 != null;
    case "navigate":
      return !!v.url && v.url.trim().length > 0;
    case "type":
      return v.text != null;
    default:
      return true;
  }
}
