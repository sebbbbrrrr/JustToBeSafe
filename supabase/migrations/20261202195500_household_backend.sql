-- JustInCase private validation backend. Fresh project only. No production data.
create schema justincase_private;
revoke all on schema justincase_private from public, anon, authenticated;
grant usage on schema justincase_private to authenticated;

create table public.households (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid not null references auth.users(id) on delete restrict,
  name text not null check (char_length(btrim(name)) between 1 and 60),
  created_at timestamptz not null default now()
);
create index households_owner_idx on public.households(owner_id);
create table public.household_members (
  household_id uuid not null references public.households(id) on delete cascade,
  user_id uuid not null references auth.users(id) on delete cascade,
  role text not null check (role in ('editor','viewer')),
  joined_at timestamptz not null default now(),
  primary key (household_id,user_id)
);
create index household_members_user_idx on public.household_members(user_id);
create table public.household_invites (
  id uuid primary key default gen_random_uuid(),
  household_id uuid not null references public.households(id) on delete cascade,
  role text not null check (role in ('editor','viewer')),
  expires_at timestamptz not null default (now() + interval '24 hours'),
  consumed_at timestamptz,
  revoked_at timestamptz
);
create index household_invites_household_idx on public.household_invites(household_id);
create table justincase_private.invite_secrets (
  invite_id uuid primary key references public.household_invites(id) on delete cascade,
  token_hash bytea not null unique
);

create table public.household_pantry_items (
  household_id uuid not null references public.households(id) on delete cascade,
  id uuid not null,
  name text not null check (char_length(btrim(name)) between 1 and 120),
  barcode text not null default '' check (barcode = '' or barcode ~ '^[0-9]{8,14}$'),
  brand text not null default '' check (char_length(brand)<=120),
  pack_size text not null default '' check (char_length(pack_size)<=80),
  location text not null default 'Pantry' check (char_length(btrim(location)) between 1 and 80),
  quantity integer not null check (quantity between 1 and 9999),
  expires_on date check (expires_on between date '1900-01-01' and date '9999-12-31'),
  emergency_reserve boolean not null default false,
  revision bigint not null default 1 check (revision > 0),
  updated_at timestamptz not null default now(),
  deleted_at timestamptz,
  primary key(household_id,id)
);
create table public.household_plans (
  household_id uuid primary key references public.households(id) on delete cascade,
  meeting_point text not null check (char_length(meeting_point)<=240),
  revision bigint not null default 1 check (revision > 0),
  updated_at timestamptz not null default now()
);
create table public.household_tasks (
  household_id uuid not null references public.households(id) on delete cascade,
  id uuid not null,
  title text not null check (char_length(btrim(title)) between 1 and 160),
  completed boolean not null default false,
  revision bigint not null default 1 check (revision > 0),
  updated_at timestamptz not null default now(),
  deleted_at timestamptz,
  primary key(household_id,id)
);
create table public.household_dependants (
  household_id uuid not null references public.households(id) on delete cascade,
  id uuid not null default gen_random_uuid(),
  kind text not null check (kind in ('dependant','pet')),
  nickname text not null check (char_length(btrim(nickname)) between 1 and 40),
  primary key(household_id,id)
);
create table justincase_private.mutation_receipts (
  household_id uuid not null references public.households(id) on delete cascade,
  actor_id uuid not null references auth.users(id) on delete cascade,
  mutation_id uuid not null,
  request_hash bytea not null,
  revision bigint not null check(revision > 0),
  primary key(household_id,actor_id,mutation_id)
);
create index mutation_receipts_actor_idx on justincase_private.mutation_receipts(actor_id);
alter table justincase_private.invite_secrets enable row level security;
alter table justincase_private.mutation_receipts enable row level security;
revoke all on all tables in schema justincase_private from public, anon, authenticated;

create function justincase_private.role_in(p_household uuid) returns text
language sql stable security definer set search_path = '' as $$
  select case when h.owner_id=(select auth.uid()) then 'owner' else m.role end
  from public.households h left join public.household_members m
    on m.household_id=h.id and m.user_id=(select auth.uid())
  where h.id=p_household
$$;
revoke execute on function justincase_private.role_in(uuid) from public, anon, authenticated;
grant execute on function justincase_private.role_in(uuid) to authenticated;

do $rls$
declare t text;
begin
  foreach t in array array['households','household_members','household_invites','household_pantry_items','household_plans','household_tasks','household_dependants']
  loop
    execute format('alter table public.%I enable row level security',t);
    execute format('revoke all on public.%I from public, anon, authenticated',t);
    execute format('grant select on public.%I to authenticated',t);
    execute format('create policy household_read on public.%I for select to authenticated using (%s)',t,
      case when t='households' then 'justincase_private.role_in(id) is not null'
           when t='household_invites' then 'justincase_private.role_in(household_id) = ''owner'''
           else 'justincase_private.role_in(household_id) is not null' end);
  end loop;
end $rls$;

-- Authenticated write entry point. The exposed RPC is invoker-only.
-- One row lock serialises changes with permission changes in the same household.
create function justincase_private.command(
  p_action text,p_household uuid,p_payload jsonb
) returns jsonb language plpgsql security definer set search_path='' as $$
<<household_op>>
declare
  actor uuid := auth.uid();
  h uuid := p_household;
  payload jsonb := coalesce(p_payload,'{}');
  caller_role text;
  target_user uuid;
  item_id uuid;
  token uuid;
  invite_id uuid;
  invite_role text;
  wanted_role text;
  expected bigint;
  result_revision bigint;
  mutation_id uuid;
  fingerprint bytea;
  old_hash bytea;
  old_revision bigint;
  removing boolean;
begin
  if actor is null then raise exception 'Sign-in required' using errcode='42501'; end if;
  if jsonb_typeof(payload) <> 'object' then raise exception 'Invalid payload' using errcode='22023'; end if;

  if p_action='create' then
    -- Link the creator atomically. No externally supplied user id.
    insert into public.households(owner_id,name) values(actor,btrim(payload->>'name'))
      returning id into h;
    return jsonb_build_object('household_id',h);
  end if;

  if p_action='accept_invite' then
    token := (payload->>'token')::uuid;
    select i.id,i.household_id,i.role into invite_id,h,invite_role
      from justincase_private.invite_secrets s
      join public.household_invites i on i.id=s.invite_id
      where s.token_hash=sha256(convert_to(token::text,'UTF8'));
    if h is null then raise exception 'Invalid or expired invite' using errcode='22023'; end if;
    perform 1 from public.households where id=h for update;
    if not found then raise exception 'Invalid or expired invite' using errcode='22023'; end if;
    if justincase_private.role_in(h) is not null then
      raise exception 'Already a member' using errcode='23505';
    end if;
    update public.household_invites set consumed_at=clock_timestamp()
      where id=invite_id and consumed_at is null and revoked_at is null and expires_at>clock_timestamp();
    if not found then raise exception 'Invalid or expired invite' using errcode='22023'; end if;
    delete from justincase_private.invite_secrets where invite_secrets.invite_id=household_op.invite_id;
    insert into public.household_members(household_id,user_id,role) values(h,actor,invite_role);
    return jsonb_build_object('household_id',h,'role',invite_role);
  end if;

  perform 1 from public.households where id=h for update;
  caller_role := justincase_private.role_in(h);
  if caller_role is null then raise exception 'Household access required' using errcode='42501'; end if;

  if p_action='leave' then
    if caller_role='owner' then raise exception 'Transfer ownership or delete household first' using errcode='22023'; end if;
    delete from public.household_members where household_id=h and user_id=actor;
    delete from justincase_private.mutation_receipts where household_id=h and actor_id=actor;
    return jsonb_build_object('ok',true);
  end if;

  if p_action in ('rename','invite','revoke_invite','set_role','remove_member','transfer','delete_household') then
    if caller_role<>'owner' then raise exception 'Owner access required' using errcode='42501'; end if;
    if p_action='rename' then
      update public.households set name=btrim(payload->>'name') where id=h;
    elsif p_action='invite' then
      token:=gen_random_uuid();
      insert into public.household_invites(household_id,role) values(h,payload->>'role') returning id into invite_id;
      insert into justincase_private.invite_secrets(invite_id,token_hash)
        values(invite_id,sha256(convert_to(token::text,'UTF8')));
      return jsonb_build_object('invite_id',invite_id,'token',token);
    elsif p_action='revoke_invite' then
      invite_id:=(payload->>'invite_id')::uuid;
      update public.household_invites set revoked_at=clock_timestamp()
        where id=invite_id and household_id=h and consumed_at is null and revoked_at is null;
      if not found then raise exception 'No active invite' using errcode='22023'; end if;
      delete from justincase_private.invite_secrets where invite_secrets.invite_id=household_op.invite_id;
    elsif p_action='delete_household' then
      delete from public.households where id=h;
    else
      target_user:=(payload->>'user_id')::uuid;
      if not exists(select 1 from public.household_members where household_id=h and user_id=target_user) then
        raise exception 'Target must be a current non-owner member' using errcode='22023';
      end if;
      if p_action='transfer' then
        update public.households set owner_id=target_user where id=h;
        delete from public.household_members where household_id=h and user_id=target_user;
        insert into public.household_members(household_id,user_id,role) values(h,actor,'editor');
      elsif p_action='set_role' then
        wanted_role:=payload->>'role';
        update public.household_members set role=wanted_role where household_id=h and user_id=target_user;
      else
        delete from public.household_members where household_id=h and user_id=target_user;
        delete from justincase_private.mutation_receipts where household_id=h and actor_id=target_user;
      end if;
    end if;
    return jsonb_build_object('ok',true);
  end if;

  if caller_role='viewer' then raise exception 'Editor access required' using errcode='42501'; end if;
  if p_action='add_dependant' then
    insert into public.household_dependants(household_id,kind,nickname)
      values(h,payload->>'kind',btrim(payload->>'nickname')) returning id into item_id;
    return jsonb_build_object('id',item_id);
  elsif p_action='delete_dependant' then
    delete from public.household_dependants where household_id=h and id=(payload->>'id')::uuid;
    if not found then raise exception 'No such dependant' using errcode='22023'; end if;
    return jsonb_build_object('ok',true);
  end if;

  if p_action not in ('pantry','plan','task') or p_action is null then
    raise exception 'Unknown household action' using errcode='22023';
  end if;
  expected:=(payload->>'expected_revision')::bigint;
  mutation_id:=(payload->>'mutation_id')::uuid;
  item_id:=(payload->>'id')::uuid;
  removing:=coalesce((payload->>'delete')::boolean,false);
  if expected is null or expected<0 or mutation_id is null or (p_action<>'plan' and item_id is null)
    or (p_action='plan' and removing) then
    raise exception 'Mutation ID and valid revision required' using errcode='22023';
  end if;
  fingerprint:=sha256(convert_to(jsonb_build_array(p_action,payload)::text,'UTF8'));
  select r.request_hash,r.revision into old_hash,old_revision
    from justincase_private.mutation_receipts r
    where r.household_id=h and r.actor_id=actor and r.mutation_id=household_op.mutation_id;
  if found then
    if old_hash<>fingerprint then raise exception 'Mutation ID reused' using errcode='22023'; end if;
    return jsonb_build_object('revision',old_revision,'replayed',true);
  end if;

  if p_action='pantry' then
    if expected=0 and not removing then
      insert into public.household_pantry_items(household_id,id,name,barcode,brand,pack_size,location,quantity,expires_on,emergency_reserve)
        values(h,item_id,btrim(payload->>'name'),coalesce(payload->>'barcode',''),coalesce(payload->>'brand',''),
          coalesce(payload->>'pack_size',''),coalesce(nullif(btrim(payload->>'location'),''),'Pantry'),
          (payload->>'quantity')::integer,nullif(payload->>'expires_on','')::date,coalesce((payload->>'emergency_reserve')::boolean,false))
        on conflict do nothing returning revision into result_revision;
    elsif removing then
      update public.household_pantry_items set deleted_at=clock_timestamp(),updated_at=clock_timestamp(),revision=revision+1,
        name='Deleted item',barcode='',brand='',pack_size='',location='Pantry',quantity=1,expires_on=null,emergency_reserve=false
        where household_id=h and id=item_id and revision=expected and deleted_at is null returning revision into result_revision;
    else
      update public.household_pantry_items set name=btrim(payload->>'name'),barcode=coalesce(payload->>'barcode',''),
        brand=coalesce(payload->>'brand',''),pack_size=coalesce(payload->>'pack_size',''),
        location=coalesce(nullif(btrim(payload->>'location'),''),'Pantry'),quantity=(payload->>'quantity')::integer,
        expires_on=nullif(payload->>'expires_on','')::date,emergency_reserve=coalesce((payload->>'emergency_reserve')::boolean,false),
        updated_at=clock_timestamp(),revision=revision+1
        where household_id=h and id=item_id and revision=expected and deleted_at is null returning revision into result_revision;
    end if;
  elsif p_action='plan' then
    if expected=0 then
      insert into public.household_plans(household_id,meeting_point) values(h,btrim(payload->>'meeting_point'))
        on conflict do nothing returning revision into result_revision;
    else
      update public.household_plans set meeting_point=btrim(payload->>'meeting_point'),
        updated_at=clock_timestamp(),revision=revision+1 where household_id=h and revision=expected returning revision into result_revision;
    end if;
  else
    if expected=0 and not removing then
      insert into public.household_tasks(household_id,id,title,completed)
        values(h,item_id,btrim(payload->>'title'),coalesce((payload->>'completed')::boolean,false))
        on conflict do nothing returning revision into result_revision;
    elsif removing then
      update public.household_tasks set title='Deleted task',completed=false,deleted_at=clock_timestamp(),
        updated_at=clock_timestamp(),revision=revision+1
        where household_id=h and id=item_id and revision=expected and deleted_at is null returning revision into result_revision;
    else
      update public.household_tasks set title=btrim(payload->>'title'),completed=coalesce((payload->>'completed')::boolean,false),
        updated_at=clock_timestamp(),revision=revision+1
        where household_id=h and id=item_id and revision=expected and deleted_at is null returning revision into result_revision;
    end if;
  end if;
  if result_revision is null then raise exception 'Revision conflict; refresh before retrying' using errcode='40001'; end if;
  insert into justincase_private.mutation_receipts(household_id,actor_id,mutation_id,request_hash,revision)
    values(h,actor,mutation_id,fingerprint,result_revision);
  return jsonb_build_object('revision',result_revision,'replayed',false);
end $$;

create function public.household_command(p_action text,p_household uuid default null,p_payload jsonb default '{}')
returns jsonb language sql security invoker set search_path='' as $$
  select justincase_private.command(p_action,p_household,p_payload)
$$;
revoke execute on function justincase_private.command(text,uuid,jsonb), public.household_command(text,uuid,jsonb) from public, anon, authenticated;
grant execute on function justincase_private.command(text,uuid,jsonb), public.household_command(text,uuid,jsonb) to authenticated;

-- Complete consistent household snapshot. Use RLS and a single statement.
-- Includes pantry/task tombstones for offline clients and excludes invite secrets.
create function public.household_snapshot(p_household uuid) returns jsonb
language sql stable security invoker set search_path='' as $$
  select jsonb_build_object(
    'household',to_jsonb(h),
    'members',coalesce((select jsonb_agg(to_jsonb(m) order by m.user_id) from public.household_members m where m.household_id=h.id),'[]'::jsonb),
    'pantry',coalesce((select jsonb_agg(to_jsonb(p) order by p.id) from public.household_pantry_items p where p.household_id=h.id),'[]'::jsonb),
    'plan',(select to_jsonb(p) from public.household_plans p where p.household_id=h.id),
    'tasks',coalesce((select jsonb_agg(to_jsonb(t) order by t.id) from public.household_tasks t where t.household_id=h.id),'[]'::jsonb),
    'dependants',coalesce((select jsonb_agg(to_jsonb(d) order by d.id) from public.household_dependants d where d.household_id=h.id),'[]'::jsonb)
  ) from public.households h where h.id=p_household
$$;
revoke execute on function public.household_snapshot(uuid) from public, anon, authenticated;
grant execute on function public.household_snapshot(uuid) to authenticated;
