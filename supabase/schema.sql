-- =====================================================================
-- LiveShot – cấu trúc dữ liệu trên Supabase
-- Cách dùng: Supabase Dashboard → SQL Editor → New query → dán toàn bộ
-- file này → Run. Chạy lại nhiều lần cũng không sao.
-- =====================================================================

-- 1. Bảng sự kiện (mỗi buổi chụp / sự kiện là một dòng)
create table if not exists public.events (
  id            uuid primary key default gen_random_uuid(),
  owner_id      uuid not null default auth.uid() references auth.users(id) on delete cascade,
  name          text not null,
  guest_token   text not null unique default replace(gen_random_uuid()::text, '-', ''),
  client_token  text not null unique default replace(gen_random_uuid()::text, '-', ''),
  submitted_at  timestamptz,
  created_at    timestamptz not null default now()
);

-- 2. Bảng ảnh đã gửi lên cho khách
create table if not exists public.photos (
  id          uuid primary key default gen_random_uuid(),
  event_id    uuid not null references public.events(id) on delete cascade,
  owner_id    uuid not null default auth.uid() references auth.users(id) on delete cascade,
  file_name   text not null,          -- vd: DSC01234 (khớp với file RAW DSC01234.ARW)
  path        text not null,          -- đường dẫn trong bucket "photos"
  hearted     boolean not null default false,
  note        text,
  created_at  timestamptz not null default now(),
  unique (event_id, file_name)
);
create index if not exists photos_event_idx on public.photos (event_id, created_at desc);

-- 3. Bảo mật: chỉ nhiếp ảnh gia (tài khoản đăng nhập) mới đọc/ghi trực tiếp
alter table public.events enable row level security;
alter table public.photos enable row level security;

drop policy if exists "owner events" on public.events;
create policy "owner events" on public.events
  for all to authenticated
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());

drop policy if exists "owner photos" on public.photos;
create policy "owner photos" on public.photos
  for all to authenticated
  using (owner_id = auth.uid())
  with check (
    owner_id = auth.uid()
    and exists (select 1 from public.events e where e.id = event_id and e.owner_id = auth.uid())
  );

-- 4. Hàm cho KHÁCH (quét QR) – chỉ xem được khi có đúng mã guest_token
create or replace function public.get_gallery(p_token text)
returns json language sql stable security definer set search_path = public as $$
  select json_build_object(
    'event', e.name,
    'photos', coalesce((
      select json_agg(json_build_object('id', p.id, 'path', p.path, 'file', p.file_name)
                      order by p.created_at desc)
      from photos p where p.event_id = e.id), '[]'::json))
  from events e
  where e.guest_token = p_token;
$$;

-- 5. Hàm cho NGƯỜI ĐƯỢC CHỤP (link chọn ảnh) – dùng client_token
create or replace function public.get_client_gallery(p_token text)
returns json language sql stable security definer set search_path = public as $$
  select json_build_object(
    'event', e.name,
    'submitted_at', e.submitted_at,
    'photos', coalesce((
      select json_agg(json_build_object('id', p.id, 'path', p.path, 'file', p.file_name,
                                        'hearted', p.hearted, 'note', p.note)
                      order by p.created_at)
      from photos p where p.event_id = e.id), '[]'::json))
  from events e
  where e.client_token = p_token;
$$;

create or replace function public.set_pick(p_token text, p_photo uuid, p_hearted boolean, p_note text)
returns boolean language sql security definer set search_path = public as $$
  with u as (
    update photos p
       set hearted = p_hearted,
           note = nullif(trim(p_note), '')
      from events e
     where e.client_token = p_token
       and p.event_id = e.id
       and p.id = p_photo
    returning 1)
  select exists (select 1 from u);
$$;

create or replace function public.submit_picks(p_token text)
returns integer language plpgsql security definer set search_path = public as $$
declare
  v_id uuid;
  n int;
begin
  update events set submitted_at = now() where client_token = p_token returning id into v_id;
  if v_id is null then
    raise exception 'Link không hợp lệ';
  end if;
  select count(*) into n from photos where event_id = v_id and hearted;
  return n;
end $$;

revoke all on function public.get_gallery(text) from public;
revoke all on function public.get_client_gallery(text) from public;
revoke all on function public.set_pick(text, uuid, boolean, text) from public;
revoke all on function public.submit_picks(text) from public;
grant execute on function public.get_gallery(text) to anon, authenticated;
grant execute on function public.get_client_gallery(text) to anon, authenticated;
grant execute on function public.set_pick(text, uuid, boolean, text) to anon, authenticated;
grant execute on function public.submit_picks(text) to anon, authenticated;

-- 6. Kho ảnh: bucket công khai "photos" (đường dẫn chứa mã sự kiện ngẫu nhiên nên không đoán được)
insert into storage.buckets (id, name, public)
values ('photos', 'photos', true)
on conflict (id) do update set public = true;

drop policy if exists "liveshot upload" on storage.objects;
create policy "liveshot upload" on storage.objects
  for insert to authenticated with check (bucket_id = 'photos');

drop policy if exists "liveshot read" on storage.objects;
create policy "liveshot read" on storage.objects
  for select to authenticated using (bucket_id = 'photos');

drop policy if exists "liveshot update" on storage.objects;
create policy "liveshot update" on storage.objects
  for update to authenticated using (bucket_id = 'photos');

drop policy if exists "liveshot delete" on storage.objects;
create policy "liveshot delete" on storage.objects
  for delete to authenticated using (bucket_id = 'photos');
