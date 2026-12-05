-- Sample sites that share a layout get different colours, so no two look the same.
update business set theme = 'forest'   where slug = 'ledger-lane-singapore';
update business set theme = 'marigold' where slug = 'sparkle-home-cleaning-manila';
update business set theme = 'marigold' where slug = 'wild-cape-stories';

-- Better photo searches where the first ones found nothing, or the wrong thing
-- ("drawing" is filtered out of photo searches, and "guitar lesson" found an old school photo).
update business set hero_query = 'adire'          where slug = 'adire-house-lagos';
update business set hero_query = 'pilaf'          where slug = 'jikoni-catering-nairobi';
update business set hero_query = 'acoustic guitar' where slug = 'escola-ritmo-sao-paulo';
update product set image_query = 'cappuccino' where image_query = 'flat white'
    and business_id = (select id from business where slug = 'flat-white-social-melbourne');
update product set image_query = 'pilaf' where image_query = 'pilau'
    and business_id = (select id from business where slug = 'jikoni-catering-nairobi');
update product set image_query = 'sketchbook' where image_query = 'portrait drawing'
    and business_id = (select id from business where slug = 'mina-draws-seoul');
update product set image_query = 'gym workout' where image_query = 'personal trainer'
    and business_id = (select id from business where slug = 'pharaoh-fitness-cairo');
