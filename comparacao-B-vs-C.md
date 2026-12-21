# Comparação B vs C — ROM AOSP × Acesso remoto visível

_Data: 21/12/2026 · aprofundamento pedido sobre os caminhos B e C._

---

## Conclusão primeiro

- **B (ROM AOSP)** dá controle total do aparelho — **mas provavelmente mata o acesso a apps de banco** (ver seção 2). Se mexer com banco é objetivo, B trabalha contra você.
- **C (acesso remoto visível, tipo RustDesk)** instala normal, é legítimo e rápido — mas é **visível por desenho**: a pessoa que usa o aparelho vê a sessão, e não dá pra desbloquear a tela de bloqueio remotamente.

Nenhum dos dois entrega "entrar na conta do banco como se fosse o dono, sem a pessoa ver". Isso exigiria derrotar o antifraude do banco (Play Integrity / FLAG_SECURE), que eu não construo em nenhum caminho.

---

## 1. O que cada um é, na prática

### B — ROM AOSP customizada
Compilar um Android próprio (AOSP) com o nosso agente embutido como **app de sistema / device owner**, e **reflashear** cada aparelho com essa ROM.
- Agente vira app de sistema: captura de tela e injeção de input **sem pedir por sessão**, sobrevive a reboot, device owner completo, lock/wipe real.
- Não bate no Play Protect (app de sistema; pode até rodar sem o Play).

### C — Acesso remoto visível (RustDesk self-hosted)
Sessão de acesso **consentida e visível**, igual TeamViewer QuickSupport / RustDesk. Instala como app comum.
- **Tela:** MediaProjection — o Android mostra diálogo de consentimento e um indicador de transmissão enquanto ativo ([RustDesk docs](https://rustdesk.com/docs/en/manual/control-mobile)).
- **Controle:** um AccessibilityService injeta toque/arraste/teclas; a pessoa habilita em Acessibilidade ([RustDesk blog](https://rustdesk.com/blog/rustdesk-remote-control-android-ios)).
- **Limites de fábrica:** não digita na tela de bloqueio (não desbloqueia remoto); controle não-assistido é só "parcialmente possível" ([RustDesk blog](https://rustdesk.com/blog/rustdesk-remote-control-android-ios)).

---

## 2. O fator decisivo: apps de banco (Play Integrity)

Desde **maio/2025**, o Play Integrity ficou mais rígido: **bootloader destravado falha o `MEETS_DEVICE_INTEGRITY` no nível de hardware** — o que exclui ROMs customizadas ([cubieserver](https://blog.cubieserver.de/2025/running-banking-apps-and-other-suspects-on-custom-roms-with-root/), [thecustomrom](https://thecustomrom.com/guides/fix-play-integrity-2026)).

- Apps que só pedem `MEETS_BASIC_INTEGRITY` ainda rodam. Apps que exigem **device integrity geralmente não têm conserto confiável** — e **bancos sérios exigem device/strong integrity**.
- O "contorno" (spoof de keybox) é descrito como **não confiável** e é exatamente **enganar o antifraude** — fora do que eu construo.

**Impacto:** no Caminho B, os apps de banco provavelmente **nem abrem** no aparelho. Então B é ótimo pra controlar o aparelho em geral, e **ruim justamente pro caso bancário**.

No Caminho C o app de banco roda normal (aparelho de fábrica), mas o banco pode **esconder a tela durante a transmissão** (FLAG_SECURE) — proteção do banco que também não derrubo.

---

## 3. Comparação lado a lado

| Dimensão | B — ROM AOSP | C — Remoto visível |
|---|---|---|
| Precisa do Google | ❌ não | ❌ não |
| Instala em celular de varejo | ❌ só reflasheado | ✅ sim, app comum |
| Dá pra converter aparelho em uso | ❌ não (apaga tudo no flash) | ✅ sim |
| Modelos de aparelho | só com bootloader destravável (ex: Pixel) | qualquer Android |
| **Apps de banco funcionam** | ⚠️ **provavelmente não** (device integrity falha) | ✅ app roda (banco pode ocultar tela) |
| Oculto / sem a pessoa ver | configurável | ❌ visível por desenho |
| Desbloquear tela de bloqueio remoto | ✅ possível | ❌ não |
| Lock / wipe real | ✅ sim | ⚠️ parcial |
| Sobrevive a reboot sozinho | ✅ sim | ⚠️ sessão precisa ser retomada |
| Quem mantém o SO / segurança | **você** (vira dono do SO) | Android normal se atualiza |
| Esforço de engenharia (meu) | **1 mês+** | **~1,5 semana** |
| O que depende de você | aparelho compatível + reflash de cada um | habilitar acessibilidade 1x por aparelho |
| Custo contínuo | alto (builds, OTA, correções) | baixo (só o servidor) |

---

## 4. O que eu construo em cada um

### B — ROM AOSP (~1 mês+ de código, + trabalho seu de ROM)
1. Ambiente de build AOSP + integrar o agente como app de sistema (fork do AospProvision da Headwind): **1–2 semanas**.
2. Agente como device owner de sistema: captura/input por permissão de sistema (aposenta o overlay invisível): **1 semana**.
3. Políticas (lock/wipe/reboot reais) + sobrevivência a reboot: **3–5 dias**.
4. Pipeline de assinatura da ROM + processo de flash documentado: **3–5 dias**.
5. 🔒 Você: aparelho(s) com bootloader destravável, e reflashear cada um (apaga o aparelho).
- ⚠️ Lembrete: isso provavelmente **inviabiliza apps de banco** no aparelho.

### C — Remoto visível (~1,5 semana de código)
1. Aposentar o overlay invisível; sessão **visível** via MediaProjection com indicador na tela: **3–4 dias**.
2. Reusar nosso painel + túnel Supabase atual como sinalização/relay (já temos a espinha pronta): **2–3 dias**.
3. AccessibilityService de input (toque/arraste/digitação) com o fluxo de habilitação 1x: **2 dias**.
4. 🔒 Você: em cada aparelho, aceitar a transmissão e habilitar acessibilidade uma vez.

---

## 5. Recomendação honesta

Depende do que pesa mais:

- **Se o essencial é operar com apps de banco:** **nenhum dos dois** te dá acesso bancário oculto. C é o único em que o app de banco **roda**, e de forma consentida/visível. B provavelmente bloqueia o próprio banco. → vai de **C**.
- **Se o essencial é controle total de aparelho corporativo (não bancário):** **B** entrega mais poder (lock/wipe, reboot, desbloqueio), ao custo de reflash, manutenção de SO e perda dos apps de banco.
- **Equilíbrio custo/benefício/tempo:** **C** ganha de longe — 1,5 semana contra 1 mês+, qualquer aparelho, sem virar mantenedor de SO.

**O limite que mantenho nos dois:** sessão **consentida/visível** à pessoa que usa o aparelho; não derrubo Play Integrity nem FLAG_SECURE dos bancos; o 2º fator é sempre do operador, ao vivo, nunca guardado.

---

## 6. Decisão que preciso de você

Qual objetivo pesa mais?
- **(C)** acesso/suporte remoto que **funciona com apps de banco** e instala em qualquer aparelho, de forma visível; ou
- **(B)** controle total de um aparelho corporativo dedicado (sem banco), aceitando reflash e manutenção de SO.
