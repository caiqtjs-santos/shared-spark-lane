# Android Enterprise — passo a passo (decisão de 21/12/2026)

Depois que o sideload foi bloqueado de forma dura pelo Play Protect (risco de
"fraude financeira"), o Android Enterprise (managed Google Play) é a **única
porta legítima** para instalar um app dessa classe no aparelho real. Ele remove
o bloqueio do Play Protect e devolve lock/wipe de verdade.

Limite mantido: só se aplica a **aparelho corporativo, com a pessoa sabendo**
que a TI pode acessar. Não serve para acesso oculto a aparelho de terceiro.

---

## O que JÁ está pronto (código meu, no repositório)
- Cliente da Android Management API sem libs do Google, auth via Web Crypto
  (`src/lib/android-management.server.ts`), com auto-diagnóstico de credenciais.
- Fluxo de cadastro: signup → criação da enterprise → política que **força a
  instalação** de `com.employeeexperience.meucelular` → token + QR por aparelho
  (`src/lib/enterprise.functions.ts`).
- Painel: cartão "Android Enterprise" + "Configurar Android Enterprise" +
  "Gerar QR de provisionamento" por aparelho.
- Callback `/ti/enterprise-callback` que conclui o cadastro.
- Agente já compatível (Caminho C: tela real visível), APK v0.3.0 assinado.

---

## O que SÓ VOCÊ faz (precisa do seu login Google) — comece por aqui

### Passo 1 — Ativar a API e criar a conta de serviço
No projeto Google Cloud **`long-carving-509414-d3`** (já é o nosso):
1. Ative a **Android Management API**
   (console.cloud.google.com → APIs e serviços → Ativar APIs → procurar
   "Android Management API" → Ativar).
2. Crie uma **conta de serviço** (IAM e administração → Contas de serviço →
   Criar). Nome qualquer, ex. `meucelular-amapi`. Não precisa de papel/role.
3. Nessa conta → aba **Chaves** → Adicionar chave → Criar nova → **JSON** →
   baixar o arquivo `.json`.

### Passo 2 — Cadastrar os secrets no Lovable
No Lovable: **More → Cloud → Secrets → Add secret**:
- `ANDROID_MANAGEMENT_SA_JSON` = **o conteúdo inteiro** do `.json` baixado
  (abra o arquivo, copie tudo, cole no valor).
- `GOOGLE_CLOUD_PROJECT_ID` = `long-carving-509414-d3`
- **Publique** o site.

> ⚠️ Risco conhecido: o Lovable às vezes não injeta secret no runtime do
> servidor (foi por isso que movemos o `service_role` pras Edge Functions do
> Supabase). Se o passo 3 reclamar que a credencial não chega, **eu movo as
> chamadas do Google pra uma Edge Function do Supabase** (onde secret é
> confiável). Isso é comigo, não precisa fazer nada.

### Passo 3 — Verificar e cadastrar a enterprise (no painel)
1. Entre no painel como TI → cartão **Android Enterprise**. Ele roda o
   auto-diagnóstico: deve dizer que as credenciais estão OK.
2. Toque em **Configurar Android Enterprise** → abre a tela do Google →
   conclua → você volta pro painel com a enterprise criada.

### Passo 4 — Provisionar o aparelho (QR)
1. O aparelho precisa estar em **reset de fábrica** (ou novo). Não dá pra
   converter um aparelho já em uso sem resetar.
2. Na tela de boas-vindas do Android, **toque 6x** no mesmo ponto → abre o
   leitor de QR.
3. No painel, no aparelho → **Gerar QR de provisionamento** → escaneie.
4. O aparelho entra como gerenciado e a política instala o app sozinho.

---

## O furo real que falta resolver (eu + você)
Para a política conseguir "forçar a instalação" do nosso app, ele precisa estar
**publicado no managed Google Play como app privado** — hoje ele só existe como
APK no site. As opções (preciso pesquisar a atual quando chegarmos aqui):
- **Google Play Console** (seção managed Google Play) — normalmente exige uma
  **conta Google Play Developer (US$ 25, uma vez)** para subir o AAB.
- Publicação de app privado ligada à própria enterprise (Custom App Publishing).

Quando os passos 1–4 estiverem de pé, eu pesquiso o caminho exato e te digo se
dá pra evitar a conta de desenvolvedor ou não.

---

## Pontos que viram retrabalho futuro (não bloqueiam)
- Sob AMAPI, quem é "dono do aparelho" é o **Android Device Policy do Google**,
  não o nosso app — então lock/wipe passam a ser comandos da API da AMAPI, não
  do `DevicePolicyManager` (que foi removido). É código novo pequeno, depois.
- A captura de tela (MediaProjection) ainda pede consentimento por sessão mesmo
  no aparelho gerenciado; dá pra pré-autorizar por política depois.
