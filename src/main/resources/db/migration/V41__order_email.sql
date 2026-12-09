-- Optional email a customer gives at checkout or booking, for their confirmation email.
alter table shop_order add column customer_email varchar(120);
