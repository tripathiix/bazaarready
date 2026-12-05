-- Stock photos from Openverse are copied here and served from BazaarReady itself, so a page never
-- depends on a far-away image host staying up.
create table stock_photo_file (
    key        varchar(40) primary key,
    full_image bytea       not null,
    thumb      bytea       not null,
    created_at timestamptz not null default now()
);

-- Whether a search has been tried on Openverse yet, so older photos are upgraded once.
alter table stock_photo add column openverse_tried boolean not null default false;
