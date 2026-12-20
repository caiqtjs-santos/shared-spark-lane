# Plano — Módulo Bancário (contas PJ e PF)

> Objetivo: o operador faz pagamentos e transferências **de qualquer lugar, sem
> depender do celular gerenciado/esquecido**, pelo canal **web** do banco
> (internet banking), com as credenciais vindas do **Cofre** e o segundo fator
> fornecido **pelo próprio operador**.
>
> Este é o caminho que funciona de verdade — sem brigar com o Android
> (FLAG_SECURE), sem espelhar o app nativo do banco, sem parecer malware para o
> Play Protect e sem acionar o antifraude dos bancos. Ver `roadmap.md` para o
> porquê de o espelhamento do app do banco ser inviável.

## O que "100% pronto" significa (honesto)

| Etapa do pagamento | Conta PJ | Conta PF |
|---|---|---|
| Guardar login (usuário/senha) e usar de qualquer aparelho | ✅ Cofre | ✅ Cofre |
| Entrar no internet banking (web) | ✅ | ✅ |
| Montar a transferência/PIX/boleto | ✅ | ✅ |
| **Confirmar** a transação (2º fator ao vivo) | ✅ token do operador | ⚠️ só com o fator da própria pessoa |
| Fazer tudo isso SEM o celular esquecido | ✅ | ⚠️ depende de o fator estar em outro aparelho que a pessoa tenha |

**PJ:** 100% do fluxo, ponta a ponta.
**PF:** 100% até a confirmação; a confirmação exige o 2º fator da pessoa. Se o
banco amarra o fator a um único aparelho e esse aparelho é o esquecido, **não há
solução remota** — é limite do banco, não do app. O app faz tudo o que é
legítimo e possível; o que fica de fora fica documentado, não "quase funcionando".

## Princípio inegociável

O **segundo fator de confirmação** (token, push, OTP) é **sempre do operador**,
num aparelho/meio que **ele mantém consigo** — nunca o celular gerenciado, nunca
armazenado ou gerado pelo nosso sistema. Guardar ou repetir esse fator para
confirmar sem ele ao vivo é exatamente o comportamento de um ATS (golpe
BrasDex): **não será construído.** O Cofre guarda senha de login, não o fator de
transação.

## Arquitetura do módulo

```
Painel → Módulo Bancário
  ├─ Cofre (Vaultwarden): credenciais do internet banking web, por conta
  ├─ Cadastro de contas: banco, tipo (PJ/PF), operadores, onde está o 2º fator
  ├─ Acesso ao internet banking:
  │     Fase A (segura): navegador do próprio operador + autofill do Cofre
  │     Fase B (opcional): navegador hospedado isolado por sessão (ver Riscos)
  └─ Confirmação: feita pelo operador, com o fator dele
```

## Pré-requisito bancário (feito uma vez, no banco — não é código)

Para cada conta, registrar o **2º fator do operador num aparelho que ele mantém**
(separado do celular gerenciado):
- **PJ:** cadastrar o operador como usuário autorizado, com token próprio
  (software token no aparelho dele, ou token físico). Padrão em conta PJ.
- **PF:** registrar o fator num aparelho que a pessoa tenha; se o banco só
  permite um aparelho, documentar que a confirmação depende dele.

Cada banco chama isso de um jeito ("chave de segurança", "token", "operador
adicional", "gerente de acesso"). **Roteiro por banco: a preencher** (depende de
quais bancos são as contas — PENDÊNCIA DE ENTRADA DO DONO).

## Fases

### Fase 1 — Cofre 100% (base de tudo)
- [ ] Publicar a Edge Function `gateway-cofre` (hoje responde **404** em produção — está no repo, não foi deployada).
- [ ] Validar o vault de ponta a ponta (criar item, ler de outro aparelho).
- [ ] Guardar as credenciais do internet banking **web** de cada conta.
- Responsável: **eu** (frontend + deploy via Supabase MCP, se autorizado; senão passo o comando).

### Fase 2 — Cadastro de contas e operadores no painel
- [ ] Tela "Contas bancárias": banco, tipo PJ/PF, apelido, link do internet banking.
- [ ] Vincular operadores autorizados e registrar **onde está o 2º fator** de cada um.
- [ ] Papéis: dono / admin / operador / desenvolvedor (expandir o login atual).
- Responsável: **eu** (frontend + backend).

### Fase 3 — Roteiro do 2º fator por banco
- [ ] Para cada banco das contas, documentar como registrar o token por operador (PJ) e o limite de PF.
- Responsável: **eu pesquiso e documento**; **depende dos bancos (entrada do dono)**.

### Fase 4 — Acesso guiado ao internet banking (Fase A)
- [ ] A partir do painel, abrir o internet banking web da conta com login preenchido pelo Cofre (autofill no navegador do operador).
- [ ] Guardar o **comprovante** do pagamento (documento de trabalho — nunca o fator).
- Responsável: **eu**.

### Fase 5 — (Opcional) Navegador hospedado isolado
- [ ] Avaliar navegador hospedado por sessão, se houver caso real de operador sem nenhum aparelho próprio. Só depois das Fases 1–4 e com as ressalvas de Riscos.
- Responsável: decidir depois.

## Riscos e limites

- **Navegador hospedado (Fase B):** rodar sessões bancárias reais num servidor
  concentra risco (se o servidor vaza, vazam as sessões) e bancos podem sinalizar
  IP de datacenter / automação. Por isso a Fase A (navegador do próprio operador)
  é a recomendada; a Fase B é opcional e só com isolamento forte.
- **PF com fator num aparelho só:** limite do banco, sem solução remota.
- **Sessão web expira em minutos:** não existe "deixar logado até esquecer o
  celular"; cada acesso loga de novo (senha do Cofre) e cada transação confirma
  ao vivo (fator do operador).

## Pendências de entrada do dono
- [ ] Quais bancos são as contas **PJ**?
- [ ] Quais bancos são as contas **PF**?
- [ ] Autorizar o deploy da `gateway-cofre` via Supabase MCP (ou rodar o comando).
