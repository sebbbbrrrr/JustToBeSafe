-- Runs in the dedicated JustInCase SQL Editor, never in production.
-- Synthetic Auth rows and all test effects roll back, including on assertion failure.
begin;

insert into auth.users(id,aud,role,email,created_at,updated_at)
values
 ('17e96836-659e-4e07-b7b9-935a3e570001','authenticated','authenticated','owner@household-test.invalid',now(),now()),
 ('17e96836-659e-4e07-b7b9-935a3e570002','authenticated','authenticated','editor@household-test.invalid',now(),now()),
 ('17e96836-659e-4e07-b7b9-935a3e570003','authenticated','authenticated','viewer@household-test.invalid',now(),now()),
 ('17e96836-659e-4e07-b7b9-935a3e570004','authenticated','authenticated','outsider@household-test.invalid',now(),now());

set local role authenticated;
do $test$
declare
  owner_id constant uuid := '17e96836-659e-4e07-b7b9-935a3e570001';
  editor_id constant uuid := '17e96836-659e-4e07-b7b9-935a3e570002';
  viewer_id constant uuid := '17e96836-659e-4e07-b7b9-935a3e570003';
  outsider_id constant uuid := '17e96836-659e-4e07-b7b9-935a3e570004';
  h uuid;
  h2 uuid;
  token text;
  viewer_token text;
  invite jsonb;
  p jsonb;
  pantry_id uuid := gen_random_uuid();
  task_id uuid := gen_random_uuid();
  dep_id uuid;
begin
  perform set_config('request.jwt.claim.sub',owner_id::text,true);
  select (public.household_command('create',null,'{"name":"Test Household"}')->>'household_id')::uuid into h;
  if h is null or public.household_snapshot(h)#>>'{household,name}' is distinct from 'Test Household' then raise exception 'create/snapshot'; end if;
  if has_table_privilege('anon','public.households','select') or has_function_privilege('anon','public.household_command(text,uuid,jsonb)','execute') then raise exception 'anonymous privileges'; end if;
  if has_table_privilege('authenticated','public.household_members','insert') then raise exception 'direct membership writes'; end if;
  if has_table_privilege('authenticated','justincase_private.invite_secrets','select') then raise exception 'invite hash exposure'; end if;

  p := public.household_command('invite',h,'{"role":"editor"}');
  token:=p->>'token';
  viewer_token:=public.household_command('invite',h,'{"role":"viewer"}')->>'token';
  invite:=public.household_command('invite',h,'{"role":"viewer"}');
  perform public.household_command('revoke_invite',h,jsonb_build_object('invite_id',invite->>'invite_id'));

  perform set_config('request.jwt.claim.sub',editor_id::text,true);
  if public.household_snapshot(h) is not null then raise exception 'pre-invite disclosure'; end if;
  begin
    perform public.household_command('accept_invite',null,jsonb_build_object('token',invite->>'token'));
    raise exception 'revoked token accepted';
  exception when invalid_parameter_value then null; end;
  if public.household_command('accept_invite',null,jsonb_build_object('token',token))->>'role' is distinct from 'editor'
    then raise exception 'wrong role'; end if;
  begin
    perform public.household_command('set_role',h,jsonb_build_object('user_id',editor_id,'role','viewer'));
    raise exception 'editor altered roles';
  exception when insufficient_privilege then null; end;
  if exists(select 1 from public.household_invites where household_id=h) then raise exception 'editor viewed invites'; end if;

  p:=jsonb_build_object('id',pantry_id,'mutation_id',gen_random_uuid(),'expected_revision',0,'name','Test lentils',
    'quantity',3,'barcode','12345678','location','Pantry','expires_on','2030-01-15','emergency_reserve',true);
  if public.household_command('pantry',h,p)->>'revision' is distinct from '1' then raise exception 'pantry insert'; end if;
  if public.household_command('pantry',h,p)->>'replayed' is distinct from 'true' then raise exception 'mutation retry'; end if;
  begin
    perform public.household_command('pantry',h,p||'{"quantity":9}');
    raise exception 'mutation ID reused with different data';
  exception when invalid_parameter_value then null; end;
  if public.household_command('pantry',h,p||jsonb_build_object('mutation_id',gen_random_uuid(),'expected_revision',1,'quantity',4))->>'revision' is distinct from '2' then raise exception 'pantry update'; end if;
  begin
    perform public.household_command('pantry',h,p||jsonb_build_object('mutation_id',gen_random_uuid(),'expected_revision',1));
    raise exception 'stale revision accepted';
  exception when serialization_failure then null; end;
  perform public.household_command('plan',h,jsonb_build_object('expected_revision',0,'mutation_id',gen_random_uuid(),'meeting_point','Test point'));
  perform public.household_command('task',h,jsonb_build_object('id',task_id,'expected_revision',0,'mutation_id',gen_random_uuid(),'title','Check supplies'));
  select (public.household_command('add_dependant',h,'{"kind":"pet","nickname":"Test pet"}')->>'id')::uuid into dep_id;

  perform set_config('request.jwt.claim.sub',viewer_id::text,true);
  begin
    perform public.household_command('accept_invite',null,jsonb_build_object('token',token));
    raise exception 'one-time invite reused';
  exception when invalid_parameter_value then null; end;
  perform public.household_command('accept_invite',null,jsonb_build_object('token',viewer_token));
  if public.household_snapshot(h)#>>'{plan,meeting_point}' is distinct from 'Test point' or
     public.household_snapshot(h)#>>'{pantry,0,quantity}' is distinct from '4' or
     public.household_snapshot(h)#>>'{tasks,0,title}' is distinct from 'Check supplies' or
     public.household_snapshot(h)#>>'{dependants,0,id}' is distinct from dep_id::text
    then raise exception 'viewer did not see shared data'; end if;
  begin
    perform public.household_command('task',h,jsonb_build_object('id',task_id,'expected_revision',1,'mutation_id',gen_random_uuid(),'title','Not allowed'));
    raise exception 'viewer modified task';
  exception when insufficient_privilege then null; end;

  perform set_config('request.jwt.claim.sub',outsider_id::text,true);
  select (public.household_command('create',null,'{"name":"Second Test Household"}')->>'household_id')::uuid into h2;
  if public.household_snapshot(h) is not null or exists(select 1 from public.household_pantry_items where household_id=h)
    then raise exception 'cross-household disclosure'; end if;
  begin
    perform public.household_command('pantry',h,p);
    raise exception 'cross-household write';
  exception when insufficient_privilege then null; end;
  perform public.household_command('delete_household',h2);

  perform set_config('request.jwt.claim.sub',owner_id::text,true);
  perform public.household_command('remove_member',h,jsonb_build_object('user_id',viewer_id));
  perform set_config('request.jwt.claim.sub',viewer_id::text,true);
  if public.household_snapshot(h) is not null then raise exception 'removed member still sees data'; end if;

  perform set_config('request.jwt.claim.sub',owner_id::text,true);
  perform public.household_command('transfer',h,jsonb_build_object('user_id',editor_id));
  begin
    perform public.household_command('delete_household',h);
    raise exception 'former owner still has admin rights';
  exception when insufficient_privilege then null; end;
  perform public.household_command('leave',h);
  if public.household_snapshot(h) is not null then raise exception 'former owner still sees household after leaving'; end if;
  perform set_config('request.jwt.claim.sub',editor_id::text,true);
  perform public.household_command('pantry',h,jsonb_build_object('id',pantry_id,'mutation_id',gen_random_uuid(),'expected_revision',2,'delete',true));
  if public.household_snapshot(h)#>>'{pantry,0,deleted_at}' is null or
     public.household_snapshot(h)#>>'{pantry,0,name}' is distinct from 'Deleted item' then raise exception 'tombstone/privacy'; end if;
  perform public.household_command('delete_dependant',h,jsonb_build_object('id',dep_id));
  perform public.household_command('delete_household',h);
  if public.household_snapshot(h) is not null then raise exception 'household deletion'; end if;
end $test$;
reset role;
select 'household_backend_smoke_passed' as result;
rollback;
