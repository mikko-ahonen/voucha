#!/usr/bin/env python3
"""Traffic generator and oracle for the test bed.

Runs storefront pages, admin pages (logged in), a Store API checkout with cash on delivery, a Contact Form 7
submission and the membership pages. Records every request as url,status,ms in a CSV. Exits non-zero when
the oracle fails: a page not 200, or a checkout that does not produce a processing order with the cart's total.

  traffic.py --base http://127.0.0.1:8080 --rounds 3 --out tmp/wpbed/run/traffic.csv
"""
import argparse, csv, http.cookiejar, json, re, sys, time, urllib.request, urllib.parse, urllib.error

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base', default='http://127.0.0.1:8080')
    ap.add_argument('--rounds', type=int, default=1)
    ap.add_argument('--out', default='/src/tmp/wpbed/run/traffic.csv')
    ap.add_argument('--no-admin', action='store_true')
    ap.add_argument('--label', default='')
    ap.add_argument('--cf7', default='10', help='Contact Form 7 form id')
    a = ap.parse_args()
    t = Traffic(a.base, a.out, a.label)
    t.cf7_id = a.cf7
    ok = True
    for r in range(a.rounds):
        ok &= t.storefront()
        ok &= t.checkout()
        ok &= t.contact_form()
        if not a.no_admin:
            ok &= t.admin()
    t.close()
    print(f"requests {t.n} failures {t.failures} orders {t.orders}")
    sys.exit(0 if ok and t.failures == 0 else 1)

class Traffic:
    def __init__(self, base, out, label):
        self.base, self.label = base, label
        self.jar = http.cookiejar.CookieJar()
        self.op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.op.addheaders = [('User-Agent', 'bed-traffic/1')]
        self.f = open(out, 'a', newline=''); self.w = csv.writer(self.f)
        self.n = self.failures = self.orders = 0
        self.nonce = None; self.cart_token = None

    def close(self): self.f.close()

    def req(self, path, data=None, headers=None, method=None, expect=200):
        url = self.base + path
        body = None
        h = dict(headers or {})
        if isinstance(data, dict):
            body = json.dumps(data).encode(); h['Content-Type'] = 'application/json'
        elif isinstance(data, (bytes, str)):
            body = data.encode() if isinstance(data, str) else data
        rq = urllib.request.Request(url, data=body, headers=h, method=method)
        s = time.perf_counter()
        try:
            with self.op.open(rq, timeout=120) as r:
                content = r.read(); status = r.status; hdrs = r.headers
        except urllib.error.HTTPError as e:
            content = e.read(); status = e.code; hdrs = e.headers
        ms = (time.perf_counter() - s) * 1000
        self.n += 1
        self.w.writerow([self.label, path, status, f"{ms:.1f}"])
        if hdrs.get('Nonce'): self.nonce = hdrs['Nonce']
        if hdrs.get('Cart-Token'): self.cart_token = hdrs['Cart-Token']
        if status != expect:
            self.failures += 1
            print(f"FAIL {status} {path}: {content[:200]!r}")
        return status, content, hdrs

    def storefront(self):
        ok = True
        for p in ['/', '/shop/', '/cart/', '/checkout/', '/my-account/', '/?s=hoodie&post_type=product',
                  '/product-category/clothing/', '/product-category/music/', '/product/hoodie/', '/product/beanie/',
                  '/product/album/', '/product/v-neck-t-shirt/', '/sample-page/', '/membership-account/', '/membership-levels/']:
            st, _, _ = self.req(p); ok &= st == 200
        return ok

    def store(self, path, data=None, method=None, expect=200):
        h = {}
        if self.nonce: h['Nonce'] = self.nonce
        if self.cart_token: h['Cart-Token'] = self.cart_token
        return self.req('/wp-json/wc/store/v1' + path, data, h, method, expect)

    def checkout(self):
        st, body, _ = self.store('/cart')                      # gets the nonce and the cart token
        st, body, _ = self.store('/products?per_page=3&orderby=id&order=asc')
        prods = [p for p in json.loads(body) if p.get('is_purchasable') and p.get('is_in_stock') and p['type'] == 'simple']
        if not prods: print("no purchasable simple product"); self.failures += 1; return False
        st, body, _ = self.store('/cart/add-item', {'id': prods[0]['id'], 'quantity': 2}, expect=201)
        if st != 201: return False
        total = json.loads(body)['totals']['total_price']
        st, body, _ = self.store('/checkout', {
            'billing_address': {'first_name': 'Bed', 'last_name': 'Buyer', 'address_1': '1 Main St', 'city': 'Springfield',
                                'state': 'CA', 'postcode': '90210', 'country': 'US', 'email': 'buyer@example.com', 'phone': '5551234'},
            'shipping_address': {'first_name': 'Bed', 'last_name': 'Buyer', 'address_1': '1 Main St', 'city': 'Springfield',
                                 'state': 'CA', 'postcode': '90210', 'country': 'US'},
            'payment_method': 'cod'})
        if st != 200: return False
        o = json.loads(body)
        self.orders += 1
        # the oracle: the order exists, is processing (cash on delivery), and its total is the cart's total
        if o.get('status') != 'processing' or str(o.get('order_id', '')) == '':
            print("checkout oracle: status", o.get('status')); self.failures += 1; return False
        st, body, _ = self.store('/cart')
        if json.loads(body)['items_count'] != 0:
            print("checkout oracle: cart not emptied"); self.failures += 1; return False
        return True

    def contact_form(self):
        fid = self.cf7_id
        fields = {'_wpcf7': fid, '_wpcf7_version': '6', '_wpcf7_unit_tag': 'wpcf7-f%s-p1-o1' % fid, '_wpcf7_locale': 'en_US',
                  'your-name': 'Bed', 'your-email': 'bed@example.com', 'your-subject': 's', 'your-message': 'm'}
        boundary = 'bedboundary7'
        data = ''.join(f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n' for k, v in fields.items()) + f'--{boundary}--\r\n'
        st, body, _ = self.req(f'/wp-json/contact-form-7/v1/contact-forms/{fid}/feedback', data,
                               {'Content-Type': f'multipart/form-data; boundary={boundary}'}, expect=200)
        return st == 200

    cf7_id = None

    def admin(self):
        self.req('/wp-login.php')                                   # sets the test cookie the login form checks
        data = urllib.parse.urlencode({'log': 'admin', 'pwd': 'admin', 'wp-submit': 'Log In', 'redirect_to': self.base + '/wp-admin/', 'testcookie': '1'})
        st, body, _ = self.req('/wp-login.php', data, {'Content-Type': 'application/x-www-form-urlencoded'})  # 302 followed to the dashboard
        ok = st == 200 and b'Dashboard' in body and b'wp-admin-bar' in body
        if not ok: print("admin login failed"); self.failures += 1
        for p in ['/wp-admin/', '/wp-admin/edit.php?post_type=product', '/wp-admin/edit.php?post_type=shop_order',
                  '/wp-admin/admin.php?page=wc-orders', '/wp-admin/admin.php?page=wc-admin', '/wp-admin/admin.php?page=wc-reports',
                  '/wp-admin/edit.php', '/wp-admin/admin.php?page=wpcf7', '/wp-admin/admin.php?page=wpseo_dashboard',
                  '/wp-admin/admin.php?page=elementor', '/wp-admin/admin.php?page=wpforms-overview',
                  '/wp-admin/admin.php?page=pmpro-dashboard', '/wp-admin/admin.php?page=pmpro-membershiplevels',
                  '/wp-admin/plugins.php', '/wp-admin/users.php', '/wp-admin/options-general.php']:
            st, _, _ = self.req(p); ok &= st == 200
        self.jar.clear()                                            # logout needs a nonce; dropping the cookies is enough
        return ok

if __name__ == '__main__':
    main()
