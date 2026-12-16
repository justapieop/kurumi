INSERT INTO login_methods (id)
SELECT 'password'
WHERE NOT EXISTS (SELECT 1 FROM login_methods WHERE id = 'password');
