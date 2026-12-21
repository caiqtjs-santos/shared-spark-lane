-- "O celular É o navegador": o painel passa a DIRIGIR o navegador do aparelho
-- (barra de endereço + teclado), não só tocar na tela. Mesmo canal
-- session_inputs, novos kinds: navigate (abrir URL), type (digitar no campo em
-- foco), back, reload. É o que permite o "primeiro acesso" logado — logar uma
-- vez pelo painel e os cookies ficarem gravados no WebView do aparelho.

alter table public.session_inputs
  add column if not exists text text,
  add column if not exists url text;

-- navigate/type/back/reload não têm coordenada: x/y passam a poder ser nulos
-- (os checks 0..1 continuam valendo quando houver valor; CHECK passa em NULL).
alter table public.session_inputs
  alter column x drop not null,
  alter column y drop not null;

alter table public.session_inputs
  drop constraint if exists session_inputs_kind_check;
alter table public.session_inputs
  add constraint session_inputs_kind_check
  check (kind in ('tap', 'swipe', 'navigate', 'type', 'back', 'reload'));
