-- Two Kirana Plus photos were wrong: "indian spices bowls" picked bocce balls, "wheat flour sack" a man carrying sacks.
update product set image_query = 'masala dabba spice box' where name = 'Spice box' and business_id = (select id from business where slug = 'kirana-plus');
update product set image_query = 'atta wheat flour chapati dough' where name = 'Atta' and business_id = (select id from business where slug = 'kirana-plus');
