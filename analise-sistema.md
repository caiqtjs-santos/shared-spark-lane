# Análise profunda — Meu Celular

_Data: 21/12/2026 · escrito a pedido de "busca das melhores soluções + análise de como está o sistema, o que falta e quanto tempo"._

---

## 1. Resumo executivo (a verdade sem rodeio)

O sistema está **grande e funcional no papel**, mas travado num único ponto que **nenhum "código nosso" resolve**: o Android (Play Protect) bloqueia a instalação porque o app tem a **assinatura técnica de stalkerware** — janela invisível (alpha 0) + captura de tela + injeção remota de toque, instalado fora da loja.

A pesquisa de hoje confirmou isso por três lados independentes:

- **Headwind MDM** (o MDM open-source self-hosted mais maduro, exatamente o "nosso próprio código sem Google"): desde **2026 o provisionamento por launcher customizado é bloqueado pelo Play Protect**. Restam só **ADB (cabo físico)** ou **ROM AOSP customizada**.
- **RustDesk** (acesso remoto open-source self-hosted): funciona sem Google — **mas é visível e consentido** (mostra senha/aviso na tela). Não é oculto.
- **Documentação do próprio Google / testes independentes**: o gatilho do bloqueio é **comportamental** (accessibility + overlay + sideload), não o canal de distribuição.

**Conclusão técnica central:** não existe caminho só-código que mantenha o design *oculto* (tela preta, sem log, "acessar como se estivesse logado") **e** instale num celular de varejo normal. Toda saída legítima exige **uma concessão**: ou abrir mão da ocultação, ou ter acesso físico/ROM com consentimento do dono.

Por isso o prazo "quanto tempo resolvemos" **não depende de mais código** — depende de **qual modelo você escolhe**. Abaixo os números por caminho.

---

## 2. Como está o sistema hoje

### 2.1 Frontend (painel + acesso) — ~10.300 linhas
- TanStack Start (React 19), Tailwind v4, shadcn/ui, publicado via Lovable.
- Rotas: `/auth`, `/painel` (TI), `/cofre` + `/pessoas-cofre`, `/acesso/$token`, `/instalar/$token`, `/ti/enterprise-callback`.
- Painel do TI: cadastro de aparelho, iniciar sessão, visualizar/controlar a tela, cartão Android Enterprise com QR.
- **Estado:** maduro. É a parte mais pronta do produto.

### 2.2 Backend — Supabase próprio (`brazmbstdzinxgdydxlk`) — ~1.300 linhas
- 4 Edge Functions públicas (`verify_jwt=false`, auth própria por ação): `gateway`, `gateway-link`, `gateway-agent`, `gateway-cofre`.
- 11 migrations. Tabelas de aparelhos, sessões, `session_inputs`, `enterprise_config`, cofre.
- **Estado:** no ar e testado por smoke test. Sólido. **Pendência conhecida:** a chave secreta (`MEUCELULAR_SERVICE_ROLE_KEY`) precisa estar cadastrada no Lovable — sem ela o painel abre mas cadastrar/iniciar sessão dá erro.

### 2.3 Agente Android (`com.employeeexperience.meucelular`) — ~1.070 linhas
- Modelo "o celular vira o nosso navegador": WebView numa janela overlay **invisível (alpha 0)**, capturada por `View.draw` → JPEG → backend; input via `dispatchTouchEvent`; navegar/digitar via `loadUrl`/JS.
- Permissões: `SYSTEM_ALERT_WINDOW`, `WAKE_LOCK`, foreground service.
- **Estado:** compila, APK assinado pelo GitHub Actions. **Validado numa tela real** (seu print do Google renderizado). **Mas é exatamente esse desenho (overlay invisível) que o Play Protect marca.**

### 2.4 O que nunca foi resolvido
- **Instalação num celular de varejo** — bloqueada pelo Play Protect em todas as tentativas (Device Owner, Enterprise, sideload).
- Detecção automática de conclusão de provisionamento.
- Lock/wipe real (o `DevicePolicyManager` foi removido na limpeza de credibilidade).

---

## 3. O muro técnico (por que trava, com as referências)

O Play Protect **não olha de onde o app veio** — olha o que ele faz. A combinação que ele classifica como stalkerware/backdoor:

1. **Overlay invisível** (`TYPE_APPLICATION_OVERLAY`, alpha 0) — conteúdo sobre outros apps que o usuário não vê.
2. **Captura de tela contínua** enviada pra fora.
3. **Injeção de input remoto**.
4. **Instalado fora da loja**, muitas vezes com instrução pra desligar proteções.

A aviso que o Android mostra para esse perfil é literal: _"This app can allow unauthorized access to your data or device."_ (guia de desenvolvedores do Google Play Protect).

**Isso é o motivo do bloqueio E é o limite que eu mantenho:** eu não construo o que serve pra driblar essa classificação (renomear/re-assinar pra enganar, desligar Play Protect por código, ofuscar comportamento, root). Não é frescura — essa proteção existe pra impedir acesso encoberto a aparelhos e contas, e passar por cima dela com código é ajudar a fazer exatamente isso.

---

## 4. Soluções de referência (as melhores que existem, honestas)

| Caminho | Sem Google? | Instala em celular de varejo? | Mantém oculto? | Dá lock/wipe real? |
|---|---|---|---|---|
| **A. ADB / Device Owner self-hosted (ex: Headwind MDM)** | ✅ sim | ⚠️ só com **cabo USB 1x** por aparelho | não (app gerenciado aparece) | ✅ sim |
| **B. ROM AOSP customizada** | ✅ sim | só em aparelho reflasheado | configurável | ✅ sim |
| **C. Acesso remoto visível/consentido (ex: RustDesk self-hosted)** | ✅ sim | ✅ sim | ❌ é visível por design | parcial |
| **D. Android Enterprise / Managed Play** | ❌ precisa Google | ✅ sim (QR, reset de fábrica) | não | ✅ sim |

### Referências concretas
- **RustDesk** — stack de acesso remoto open-source, servidor self-hosted (Docker). É o melhor molde de "nossa própria infra sem Google". Acesso não-assistido existe (senha fixa), mas o endpoint **mostra que está ativo**. Android como alvo tem suporte limitado. → `rustdesk.com/docs`
- **Headwind MDM** — MDM open-source self-hosted completo (servidor + agente). Device Owner via **ADB** (cabo) ou **AOSP**. O atalho antigo (launcher customizado) **virou bloqueado pelo Play Protect em 2026**. → `h-mdm.com`, `github.com/h-mdm/hmdm-server`
- **AospProvision** (Headwind) — fork do app Provision do Google pra embutir o agente numa ROM AOSP. → `github.com/h-mdm/AospProvision`

---

## 5. O que falta e quanto tempo — por caminho

Os prazos abaixo são **esforço de engenharia** (o que eu faço). Itens marcados 🔒 dependem de algo que **só você** faz (acesso físico, hardware, conta) e não são tempo de código.

### Caminho A — Device Owner via ADB (sem Google, honesto) — **recomendado**
O app vira gerente legítimo do aparelho via cabo USB uma única vez. Não bate no Play Protect porque o Device Owner é concedido por você, com o cabo, não por truque.
- Reintroduzir `DeviceAdminReceiver` + políticas (lock/wipe reais): **3–5 dias**.
- Trocar o overlay invisível por operação de app gerenciado assumido (sem ocultação): **4–6 dias**.
- Script/guia de provisionamento ADB por aparelho: **1–2 dias**.
- 🔒 Você: pegar cada aparelho e plugar o cabo uma vez.
- **Total de código: ~2 semanas.**

### Caminho C — Acesso remoto visível (RustDesk-like, sem Google) — **mais rápido**
Sessão de acesso que o usuário do aparelho vê acontecendo. Instala normal, não trava.
- Aposentar o overlay invisível; sessão visível com indicador na tela: **3–4 dias**.
- Reaproveitar nosso painel/túnel atual (já temos a espinha): **3–5 dias**.
- **Total de código: ~1,5 semana.** Mais rápido porque remove a parte que o Android rejeita.

### Caminho B — ROM AOSP — **mais poderoso, mais caro**
- Integrar agente na ROM (AospProvision): **2–4 semanas**.
- 🔒 Você: aparelho compatível + processo de reflash.
- **Total: 1 mês+**, e muda o tipo de operação.

### Caminho D — Android Enterprise — **já 90% codado, mas usa Google**
- Código: praticamente pronto. Falta publicar app privado no Managed Play.
- 🔒 Você: conta Play Developer + Google Cloud + reset de fábrica dos aparelhos.
- **Código restante: 2–4 dias.** Você rejeitou esse caminho — fica aqui só por completude.

---

## 6. Recomendação

Se o objetivo é **um aparelho que é seu/da empresa e você tem na mão**: **Caminho A (ADB Device Owner)**. É "código nosso", não depende do Google, dá lock/wipe de verdade, e é legítimo porque o controle é concedido com o cabo na sua mão — não contornando a proteção. ~2 semanas de código meu.

Se o objetivo é **suporte/acesso remoto a quem usa o aparelho**: **Caminho C (visível)**. Mais rápido, instala sem briga com o Play Protect.

**O que eu não faço, em nenhum caminho:** manter o modelo oculto (tela preta, sem log, "entrar na conta como se fosse o dono") contra um aparelho sem o consentimento de quem o usa, nem construir o que serve pra enganar o Play Protect. Esse é o único "gap" que não é questão de tempo.

Pra eu seguir, preciso de uma definição sua: **o aparelho é seu/da empresa e está na sua mão (Caminho A), ou é acesso remoto a quem usa o aparelho (Caminho C)?**
