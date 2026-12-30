const {chromium}=require('playwright');
const cp=require('child_process');
const assert=require('assert');
(async()=>{
const start=()=>cp.spawn('python',['desktop/host.py','--bind','127.0.0.1','--format','lavfi','--device','sine=frequency=440']);
let server=start(), browser;
try{
 browser=await chromium.launch({executablePath:'/usr/bin/chromium',args:['--no-sandbox']});
 const page=await browser.newPage({viewport:{width:360,height:720}});
 page.on('pageerror',console.error);
 page.setDefaultTimeout(7000);
 await page.goto('http://127.0.0.1:8080/');
 await page.click('#btnPlay');
 await page.waitForSelector('text=ms queued');
 await page.click('summary');
 await page.locator('#bass').fill('5');
 await page.locator('#volume').fill('45');
 assert(await page.evaluate(()=>gain.gain.value < .46 && bass.gain.value === 5));
 console.log('PCM playback, bass and gain passed');
 await page.click('#btnPlay');
 await page.check('#opus');
 await page.click('#btnPlay');
 await page.waitForFunction(()=>document.querySelector('audio').currentTime>0.15);
 console.log('Opus playback passed');
 server.kill();
 await page.waitForSelector('text=Reconnecting',{timeout:10000});
 console.log('Retry entered');
 server=start();
 await page.waitForFunction(()=>document.querySelector('audio').currentTime>0.15,null,{timeout:12000});
 console.log('Restored after host restart');
}finally{server.kill(); if(browser)await browser.close()}
})()
