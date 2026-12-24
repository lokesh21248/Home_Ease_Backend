package com.homeease.backend.payment;
import java.util.UUID;
import static com.homeease.backend.payment.SandboxPaymentEvidence.*;
public class SandboxPaymentEvidenceCheck {
    static int checks;
    static UUID fixture=UUID.fromString("12345678-1234-1234-1234-123456789abc");
    static String id=HyperswitchSandboxClient.paymentId(fixture);
    static final String merchant="merchant_test", profile="pro_test";
    static Payment p(String id, String m, String profile, String cur, Long amount, Long captured, String status, String method, String link) {
        return new Payment(id,m,profile,cur,amount,captured,status,method,link);
    }
    static void check(boolean b) { checks++; if(!b) throw new AssertionError("check "+checks); }
    static void reject(Runnable f) { try { f.run(); throw new AssertionError("expected reject"); } catch(IllegalArgumentException e){checks++;} }
    public static void main(String[] args) throws Exception {
        String url="https://sandbox.hyperswitch.io/payment_link/test";
        var pending=verify(fixture,merchant,profile,p(id,merchant,profile,"INR",1000L,null,"requires_payment_method",null,url));
        check(!pending.capturedVerified()); check(url.equals(pending.checkoutUrl()));
        var capture=verify(fixture,merchant,profile,p(id,merchant,profile,"INR",1000L,1000L,"succeeded","upi_intent",url));
        check(capture.capturedVerified()); check(capture.checkoutUrl()==null);
        reject(()->verify(fixture,merchant,profile,p("other",merchant,profile,"INR",1000L,1000L,"succeeded","upi_intent",null)));
        reject(()->verify(fixture,merchant,profile,p(id,"other",profile,"INR",1000L,1000L,"succeeded","upi_intent",null)));
        reject(()->verify(fixture,merchant,profile,p(id,merchant,"other","INR",1000L,1000L,"succeeded","upi_intent",null)));
        reject(()->verify(fixture,merchant,profile,p(id,merchant,profile,"USD",1000L,1000L,"succeeded","upi_intent",null)));
        reject(()->verify(fixture,merchant,profile,p(id,merchant,profile,"INR",999L,1000L,"succeeded","upi_intent",null)));
        reject(()->verify(fixture,merchant,profile,p(id,merchant,profile,"INR",1000L,null,"succeeded","upi_intent",null)));
        reject(()->verify(fixture,merchant,profile,p(id,merchant,profile,"INR",1000L,900L,"succeeded","upi_intent",null)));
        reject(()->verify(fixture,merchant,profile,p(id,merchant,profile,"INR",1000L,1000L,"succeeded","card",null)));
        reject(()->verify(fixture,merchant,profile,p(id,merchant,profile,"INR",1000L,1000L,"unknown","upi_intent",null)));
        for(String bad:new String[]{"https://api.hyperswitch.io/payment_link/test","http://sandbox.hyperswitch.io/payment_link/test","https://sandbox.hyperswitch.io.bad.example/payment_link/test","https://x@sandbox.hyperswitch.io/payment_link/test","https://sandbox.hyperswitch.io/payment_link/../admin","https://sandbox.hyperswitch.io/payment_link/%2e%2e/admin"})
            reject(()->verify(fixture,merchant,profile,p(id,merchant,profile,"INR",1000L,null,"processing",null,bad)));
        String rid=HyperswitchSandboxClient.refundId(fixture);
        check(verifyRefund(fixture,profile,new Refund(rid,id,profile,"INR",1000L,"succeeded")).refundedVerified());
        check(!verifyRefund(fixture,profile,new Refund(rid,id,profile,"INR",1000L,"pending")).refundedVerified());
        reject(()->verifyRefund(fixture,profile,new Refund(rid,id,profile,"INR",999L,"succeeded")));
        reject(()->verifyRefund(fixture,profile,new Refund(rid,"other",profile,"INR",1000L,"succeeded")));
        reject(()->verifyRefund(fixture,profile,new Refund(rid,id,"other","INR",1000L,"succeeded")));
        var client=new HyperswitchSandboxClient("placeholder");
        var request=client.createUpiRequest(fixture,java.math.BigDecimal.TEN,profile);
        check(request.uri().toString().equals("https://sandbox.hyperswitch.io/payments"));
        reject(()->client.createUpiRequest(fixture,java.math.BigDecimal.TEN,"a\"b"));
        System.out.println("PASS: "+checks+" sandbox evidence checks; no network calls");
    }
}
