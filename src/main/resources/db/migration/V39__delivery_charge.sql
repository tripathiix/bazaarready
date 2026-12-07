-- A flat delivery charge per order, optionally free above an amount. Kept on each order so a later
-- change to the charge never alters an order already placed.
alter table site_extras add column delivery_fee_paise bigint;
alter table site_extras add column free_delivery_above_paise bigint;
alter table shop_order add column delivery_paise bigint not null default 0;
