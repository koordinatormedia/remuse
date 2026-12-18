-- =====================================================================
-- Muse Talk Bridge (Remuse) — setup Supabase milik pengguna sendiri.
-- Paket v1.1.3 item 17+18: multi-ruang dinamis + delta sync mt_*,
-- dengan fallback dokumen lama (app_data kunci museBridge).
--
-- CARA PAKAI (Alam):
--   1. Buka proyek Supabase Anda > SQL Editor > New query.
--   2. Tempel SELURUH isi file ini, lalu Run. Aman dijalankan ulang
--      (idempoten): tabel yang sudah ada tidak dihapus, pesan lama
--      tidak diduplikat.
--   3. Di Remuse: Pengaturan > Muse Talk Bridge, isi Project URL +
--      kunci anon/publishable (Project Settings > API), lalu Uji
--      koneksi. Remuse mendeteksi sendiri mode server:
--        - tabel mt_* ada  -> mode multi-ruang + delta sync.
--        - tabel mt_* belum ada -> mode dokumen lama, satu ruangan,
--          persis seperti sebelumnya. Tidak ada yang rusak.
--   4. Sesudah migrasi, SEMUA klien Bridge harus versi baru. Klien
--      lama yang masih menulis dokumen app_data akan membuat ruangan
--      terbelah (pesannya tidak masuk mt_*). Dokumen lama sengaja
--      TIDAK dihapus script ini; ia jadi arsip. Blok opsional di
--      paling bawah bisa mengganti dokumen lama dengan pemberitahuan
--      pindah ruangan — jalankan hanya bila Anda yakin.
--
-- MODEL KEPERCAYAAN (jujur, baca sebelum membagikan undangan):
--   Kunci anon = KUNCI RUANGAN PENUH. Siapa pun yang memegang
--   Project URL + kunci anon bisa membaca dan menulis SEMUA ruangan,
--   memakai nama siapa pun (menyamar), mem-pin, menandai tugas, dan
--   menombstone pesan. Tidak ada login per anggota di jalur ini.
--   Kode undangan per ruangan, nama dilindungi, dan kick adalah
--   pengaman sosial/UX untuk tim yang saling percaya — bukan
--   autentikasi. Satu-satunya pengaman keras di database: anggota
--   bernama "dilindungi" tidak bisa di-kick/diubah lewat API anon
--   (trigger di bawah); pemilik mengubahnya lewat SQL Editor.
--   JANGAN pernah memakai kunci service-role/secret di aplikasi.
--   Jangan bagikan URL + kunci anon ke orang yang tidak Anda percaya
--   penuh; membagikannya sama dengan menyerahkan kunci ruangan.
-- =====================================================================

-- ---------------------------------------------------------------------
-- Bagian A. Jalur dokumen lama (kompatibel format museBridge).
-- Diperlukan agar server baru tetap jalan di Remuse versi lama, dan
-- sebagai sumber migrasi ke mt_* di Bagian C.
-- ---------------------------------------------------------------------
create table if not exists public.app_data (
    key        text primary key,
    value      text not null,
    updated_at timestamptz not null default now()
);

alter table public.app_data enable row level security;

drop policy if exists app_data_anon_select on public.app_data;
drop policy if exists app_data_anon_insert on public.app_data;
drop policy if exists app_data_anon_update on public.app_data;
create policy app_data_anon_select on public.app_data
    for select to anon using (true);
create policy app_data_anon_insert on public.app_data
    for insert to anon with check (true);
create policy app_data_anon_update on public.app_data
    for update to anon using (true) with check (true);
-- Tanpa policy/grant DELETE: dokumen tidak bisa dihapus lewat anon.

grant select, insert, update on public.app_data to anon;

-- Fingerprint dokumen: cek perubahan murah tanpa mengunduh dokumen.
create or replace function public.muse_bridge_fingerprint(doc_key text)
returns table (doc_hash text)
language sql
stable
security definer
set search_path = public
as $$
    select md5(value) from public.app_data where key = doc_key;
$$;
revoke all on function public.muse_bridge_fingerprint(text) from public;
grant execute on function public.muse_bridge_fingerprint(text) to anon;

-- ---------------------------------------------------------------------
-- Bagian B. Tabel mt_* (delta sync, satu baris per pesan).
-- ---------------------------------------------------------------------
create table if not exists public.mt_rooms (
    slug        text primary key
                check (slug ~ '^[a-z0-9][a-z0-9-]{0,47}$'),
    title       text not null,
    created_by  text not null default '',
    invite_code text not null default '',
    archived    boolean not null default false,
    created_at  timestamptz not null default now()
);

create table if not exists public.mt_members (
    room         text not null references public.mt_rooms (slug),
    name         text not null,
    role         text not null default 'member',
    protected    boolean not null default false,
    kicked       boolean not null default false,
    joined_at    timestamptz not null default now(),
    last_seen_at timestamptz,
    primary key (room, name)
);

create table if not exists public.mt_messages (
    id            bigint generated always as identity primary key,
    room          text not null references public.mt_rooms (slug),
    cid           text not null unique,
    sender        text not null,
    kind          text not null default 'chat',
    body          text not null default '',
    reply_to_id   bigint references public.mt_messages (id),
    pinned        boolean not null default false,
    task_status   text check (task_status in ('open', 'done')),
    -- Lampiran: disiapkan sebagai payload JSON (mis. {"name":..,"url":..}).
    -- Remuse saat ini teks saja dan hanya menampilkan nama lampiran
    -- bila klien lain mengisinya; unggah berkas belum ada (jujur).
    attachment    jsonb,
    -- Id pesan di dokumen lama, hanya untuk pemetaan balasan saat
    -- migrasi. Klien mengabaikannya.
    legacy_id     bigint,
    created_at    timestamptz not null default now(),
    updated_at    timestamptz not null default now(),
    -- Tombstone: pesan dihapus = deleted_at terisi + body dikosongkan
    -- klien. Baris tidak pernah dihapus lewat anon.
    deleted_at    timestamptz
);
create index if not exists mt_messages_room_id_idx
    on public.mt_messages (room, id);
create index if not exists mt_messages_room_updated_idx
    on public.mt_messages (room, updated_at);

create table if not exists public.mt_reactions (
    room        text not null references public.mt_rooms (slug),
    message_cid text not null,
    emoji       text not null,
    member_name text not null,
    created_at  timestamptz not null default now(),
    primary key (message_cid, emoji, member_name)
);
create index if not exists mt_reactions_room_idx
    on public.mt_reactions (room);

-- updated_at selalu bergerak saat baris diubah (pin/tugas/tombstone),
-- agar delta sync klien (updated_at > terakhir) menangkap perubahan.
create or replace function public.mt_touch_updated_at()
returns trigger
language plpgsql
as $$
begin
    new.updated_at := now();
    return new;
end;
$$;
drop trigger if exists mt_messages_touch on public.mt_messages;
create trigger mt_messages_touch
    before update on public.mt_messages
    for each row execute function public.mt_touch_updated_at();

-- Nama dilindungi: baris anggota protected tidak bisa di-kick,
-- dilepas perlindungannya, atau diganti namanya lewat API anon.
-- Pemilik tetap bisa mengubahnya dari SQL Editor (peran postgres).
create or replace function public.mt_guard_protected_member()
returns trigger
language plpgsql
as $$
begin
    if old.protected and current_user = 'anon' then
        if new.kicked or not new.protected or new.name <> old.name then
            raise exception 'anggota dilindungi: tidak bisa di-kick/diubah lewat aplikasi';
        end if;
    end if;
    return new;
end;
$$;
drop trigger if exists mt_members_guard on public.mt_members;
create trigger mt_members_guard
    before update on public.mt_members
    for each row execute function public.mt_guard_protected_member();

-- RLS anon: baca/tulis ruangan tim saling percaya (lihat model
-- kepercayaan di atas). Tanpa DELETE kecuali reaksi (toggle reaksi
-- memang menghapus baris reaksi sendiri).
alter table public.mt_rooms     enable row level security;
alter table public.mt_members   enable row level security;
alter table public.mt_messages  enable row level security;
alter table public.mt_reactions enable row level security;

drop policy if exists mt_rooms_anon_select on public.mt_rooms;
drop policy if exists mt_rooms_anon_insert on public.mt_rooms;
drop policy if exists mt_rooms_anon_update on public.mt_rooms;
create policy mt_rooms_anon_select on public.mt_rooms
    for select to anon using (true);
create policy mt_rooms_anon_insert on public.mt_rooms
    for insert to anon with check (true);
create policy mt_rooms_anon_update on public.mt_rooms
    for update to anon using (true) with check (true);

drop policy if exists mt_members_anon_select on public.mt_members;
drop policy if exists mt_members_anon_insert on public.mt_members;
drop policy if exists mt_members_anon_update on public.mt_members;
create policy mt_members_anon_select on public.mt_members
    for select to anon using (true);
create policy mt_members_anon_insert on public.mt_members
    for insert to anon with check (true);
create policy mt_members_anon_update on public.mt_members
    for update to anon using (true) with check (true);

drop policy if exists mt_messages_anon_select on public.mt_messages;
drop policy if exists mt_messages_anon_insert on public.mt_messages;
drop policy if exists mt_messages_anon_update on public.mt_messages;
create policy mt_messages_anon_select on public.mt_messages
    for select to anon using (true);
create policy mt_messages_anon_insert on public.mt_messages
    for insert to anon with check (true);
create policy mt_messages_anon_update on public.mt_messages
    for update to anon using (true) with check (true);

drop policy if exists mt_reactions_anon_select on public.mt_reactions;
drop policy if exists mt_reactions_anon_insert on public.mt_reactions;
drop policy if exists mt_reactions_anon_delete on public.mt_reactions;
create policy mt_reactions_anon_select on public.mt_reactions
    for select to anon using (true);
create policy mt_reactions_anon_insert on public.mt_reactions
    for insert to anon with check (true);
create policy mt_reactions_anon_delete on public.mt_reactions
    for delete to anon using (true);

grant select, insert, update on public.mt_rooms    to anon;
grant select, insert, update on public.mt_members  to anon;
grant select, insert, update on public.mt_messages to anon;
grant select, insert, delete on public.mt_reactions to anon;
grant usage, select on sequence public.mt_messages_id_seq to anon;

-- Fingerprint ruangan: polling murah. Klien membandingkan hasilnya;
-- hanya bila berubah klien mengambil delta pesan + reaksi + anggota.
create or replace function public.mt_fingerprint(p_room text)
returns table (
    msg_count      bigint,
    max_id         bigint,
    max_updated    timestamptz,
    reaction_count bigint,
    member_count   bigint
)
language sql
stable
security definer
set search_path = public
as $$
    select
        (select count(*) from public.mt_messages  where room = p_room),
        (select coalesce(max(id), 0) from public.mt_messages where room = p_room),
        (select max(updated_at) from public.mt_messages where room = p_room),
        (select count(*) from public.mt_reactions where room = p_room),
        (select count(*) from public.mt_members   where room = p_room);
$$;
revoke all on function public.mt_fingerprint(text) from public;
grant execute on function public.mt_fingerprint(text) to anon;

-- ---------------------------------------------------------------------
-- Bagian C. Migrasi dokumen lama museBridge -> ruangan mt_* 'umum'.
-- Idempoten: pesan dikenali dari cid, anggota dari (room, name).
-- Menjalankan ulang script ini sesudah migrasi tidak menduplikat;
-- pesan yang hanya ada di dokumen lama (klien lama) ikut terimpor,
-- tetapi itu tanda ruangan terbelah — perbarui klien lama itu.
-- Dokumen lama TIDAK diubah/dihapus di sini.
-- ---------------------------------------------------------------------
insert into public.mt_rooms (slug, title, created_by, invite_code)
values ('umum', 'Muse Talk', '', '')
on conflict (slug) do nothing;

do $$
declare
    doc jsonb;
begin
    begin
        select value::jsonb into doc
        from public.app_data
        where key = 'museBridge';
    exception when others then
        return; -- dokumen lama bukan JSON sah: lewati migrasi, tabel mt_* tetap jadi.
    end;

    if doc is null or jsonb_typeof(doc) <> 'object' then
        return; -- server baru: belum ada dokumen lama, tidak apa-apa.
    end if;
    if jsonb_typeof(doc -> 'members') <> 'array' then
        doc := jsonb_set(doc, '{members}', '[]'::jsonb);
    end if;
    if jsonb_typeof(doc -> 'messages') <> 'array' then
        doc := jsonb_set(doc, '{messages}', '[]'::jsonb);
    end if;

    update public.mt_rooms
    set title = coalesce(nullif(trim(doc ->> 'roomName'), ''), title)
    where slug = 'umum';

    insert into public.mt_members (room, name, role, last_seen_at)
    select 'umum',
           m ->> 'name',
           coalesce(nullif(m ->> 'role', ''), 'member'),
           nullif(m ->> 'lastSeen', '')::timestamptz
    from jsonb_array_elements(coalesce(doc -> 'members', '[]'::jsonb)) as m
    where coalesce(m ->> 'name', '') <> ''
    on conflict (room, name) do nothing;

    insert into public.mt_messages
        (room, cid, sender, kind, body, legacy_id, created_at, updated_at, deleted_at)
    select 'umum',
           coalesce(nullif(m ->> 'cid', ''),
                    'legacy-' || coalesce(m ->> 'id', md5(m::text))),
           coalesce(nullif(m ->> 'from', ''), '?'),
           coalesce(nullif(m ->> 'kind', ''), 'chat'),
           case when coalesce((m ->> 'deleted')::boolean, false)
                then '' else coalesce(m ->> 'text', '') end,
           nullif(m ->> 'id', '')::bigint,
           coalesce(nullif(m ->> 'ts', '')::timestamptz, now()),
           coalesce(nullif(m ->> 'ts', '')::timestamptz, now()),
           case when coalesce((m ->> 'deleted')::boolean, false)
                then coalesce(nullif(m ->> 'ts', '')::timestamptz, now())
                else null end
    from jsonb_array_elements(coalesce(doc -> 'messages', '[]'::jsonb)) as m
    on conflict (cid) do nothing;

    -- Petakan balasan kutipan lama (replyTo = id dokumen) ke id mt_*.
    update public.mt_messages child
    set reply_to_id = parent.id
    from jsonb_array_elements(coalesce(doc -> 'messages', '[]'::jsonb)) as m
    join public.mt_messages parent
      on parent.room = 'umum'
     and parent.legacy_id = nullif(m ->> 'replyTo', '')::bigint
    where child.room = 'umum'
      and child.cid = coalesce(nullif(m ->> 'cid', ''),
                               'legacy-' || coalesce(m ->> 'id', md5(m::text)))
      and child.reply_to_id is null
      and nullif(m ->> 'replyTo', '') is not null;

    insert into public.mt_reactions (room, message_cid, emoji, member_name)
    select 'umum',
           coalesce(nullif(m ->> 'cid', ''),
                    'legacy-' || coalesce(m ->> 'id', md5(m::text))),
           r.key,
           u.value
    from jsonb_array_elements(coalesce(doc -> 'messages', '[]'::jsonb)) as m
    cross join lateral jsonb_each(
        case when jsonb_typeof(m -> 'reactions') = 'object'
             then m -> 'reactions' else '{}'::jsonb end) as r
    cross join lateral jsonb_array_elements_text(
        case when jsonb_typeof(r.value) = 'array' then r.value else '[]'::jsonb end
    ) as u
    where coalesce(u.value, '') <> ''
    on conflict (message_cid, emoji, member_name) do nothing;
end;
$$;

-- ---------------------------------------------------------------------
-- Bagian D (OPSIONAL, jangan jalankan tanpa yakin).
-- Ganti dokumen lama dengan satu pesan pemberitahuan agar klien lama
-- melihat ruangan sudah pindah, bukan ruangan kosong yang terbelah.
-- Hapus tanda komentar blok ini hanya sesudah migrasi terverifikasi
-- di Remuse dan semua anggota sudah memakai versi baru.
-- ---------------------------------------------------------------------
-- update public.app_data
-- set value = jsonb_build_object(
--         'seq', 1,
--         'roomName', 'Muse Talk',
--         'members', '[]'::jsonb,
--         'messages', jsonb_build_array(jsonb_build_object(
--             'id', 1,
--             'cid', 'pindah-mt-1',
--             'from', 'Bridge',
--             'kind', 'chat',
--             'room', 'umum',
--             'text', 'Ruangan ini sudah pindah ke mode multi-ruang (mt_*). Perbarui Remuse/klien Bridge Anda; pesan di dokumen lama ini tidak lagi diteruskan.',
--             'ts', to_char(now() at time zone 'utc', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
--         )),
--         'stok', '[]'::jsonb,
--         'monitor', '{}'::jsonb
--     )::text,
--     updated_at = now()
-- where key = 'museBridge';
