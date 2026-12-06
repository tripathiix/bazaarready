-- Two searches from V36 that found nothing fitting.
update product set image_query = 'indian spices bowls' where name = 'Spice box' and business_id = (select id from business where slug = 'kirana-plus');
update product set image_query = 'student writing notebook' where name = 'Free trial class' and business_id = (select id from business where slug = 'lakshmi-maths-mysuru');
