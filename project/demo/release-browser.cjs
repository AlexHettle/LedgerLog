const { chromium, expect } = require('@playwright/test');
const { readFileSync, writeFileSync } = require('node:fs');

async function run() {
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage({baseURL: 'http://frontend:8080', viewport: {width: 1440, height: 980}});
    await page.goto('/');
    await page.getByLabel('Username').fill('admin');
    await page.getByLabel('Password').fill(readFileSync('/run/test-bootstrap/bootstrap.password', 'utf8').trim());
    await page.getByRole('button', {name: 'Sign in'}).click();
    await expect(page.getByRole('heading', {name: 'Workspace overview'})).toBeVisible();
    if (process.argv[2] === 'live') {
      await page.getByRole('navigation').getByText('Log explorer').click();
      await expect(page.locator('.live-pill')).toHaveText('Live');
      await expect(page.getByText('No records match these filters.')).toBeVisible();
      writeFileSync('/evidence/listening', 'ready');
      const payment = page.getByRole('link', {name: 'PAYMENT_PROCESSED'});
      await expect(payment).toBeVisible({timeout: 120000});
      await page.screenshot({path: '/evidence/live.png'});
    } else {
      await page.goto('/logs/' + process.argv[2]);
      await expect(page.locator('pre')).toContainText('50000');
      await expect(page.getByText('Covering checkpoint', {exact:true})).toBeVisible();
      await page.screenshot({path: '/evidence/signed.png', fullPage:true});
      await page.getByRole('button', {name:'Indexed payload'}).click();
      await expect(page.locator('pre')).toContainText(/"amount"\s*:\s*5000\b/);
      await page.getByRole('navigation').getByText('Integrity center').click();
      const finding = page.getByRole('row').filter({hasText:'payment-service'}).first();
      await finding.getByRole('button').click();
      await expect(page.getByLabel('Investigation status')).toBeVisible();
      await page.screenshot({path:'/evidence/finding.png', fullPage:true});
    }
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
